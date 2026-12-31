package org.telegram.messenger;

import org.telegram.tlgen.*;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;
import org.telegram.ui.Components.SharedMediaLayout;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;
import android.util.SparseArray;

import androidx.annotation.Nullable;
import androidx.collection.LongSparseArray;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.SQLite.SQLiteCursor;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.ForegroundDetector;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeSet;

/**
 * Folders of the feed ("Лента") and what is known about their channels. All of it lives only on this device.
 * Posts are never copied: a channel stores the id of its last post at the moment it was added (older posts are not part
 * of the feed) and the ranges of ids that were read outside the feed (they left the feed). Everything else is Telegram's own data.
 */
public class FeedController extends BaseController implements NotificationCenter.NotificationCenterDelegate {

    private static final String KEY_FOLDERS = "folders";
    private static final String KEY_CHANNEL = "channel_";
    private static final String KEY_FILTERS = "filters";
    private static final String KEY_APPEARANCE = "appearance";
    private static final String KEY_PINS = "pins";
    private static final String KEY_OPENED_FOLDER = "opened_folder";
    private static final String KEY_MAIN_FOLDER = "main_folder";
    private static final String KEY_RECOMMENDATIONS_PLACE = "recommendations_place";
    private static final String KEY_COUNTER = "counter";
    private static final String KEY_NOT_COUNTED = "not_counted";
    private static final String KEY_MEDIA_TABS = "media_tabs";
    private static final String KEY_KNOWN_TABS = "known_tabs_";
    private static final String KEY_NO_SIMILAR = "no_similar_";
    private static final int NO_SIMILAR_PERIOD = 7 * 24 * 60 * 60;

    /** Which folder the feed opens at: one of these or a folder's id. */
    public static final int MAIN_LAST_OPENED = 0;

    private static final FeedController[] Instance = new FeedController[UserConfig.MAX_ACCOUNT_COUNT];

    public static FeedController getInstance(int num) {
        FeedController localInstance = Instance[num];
        if (localInstance == null) {
            synchronized (FeedController.class) {
                localInstance = Instance[num];
                if (localInstance == null) {
                    Instance[num] = localInstance = new FeedController(num);
                }
            }
        }
        return localInstance;
    }

    private static class Channel {
        final long dialogId;
        /** Id of the last post at the moment of adding, only newer posts belong to the feed. */
        int boundary;
        /** Everything up to this id is already accounted for: read in the feed, or read elsewhere and hidden. */
        int known;
        /** Unread posts that are older than the boundary: Telegram counts them, the feed does not. */
        int oldUnread;
        /** Pairs (from exclusive, to inclusive), ascending: posts first read outside the feed. */
        final ArrayList<int[]> hidden = new ArrayList<>();

        /** Added before Telegram told about its posts, so the boundary is not known yet: the channel waits outside the feed. */
        boolean pending;
        /** Taken from a copy of the themes: what was read since then is still a part of the feed. */
        boolean restored;

        // not stored
        int lastReadMax = -1;
        int lastUnread;
        /** The unread posts up to this id are checked by the filters. */
        int filterChecked;
        int filterCheckedCount;
        /** Folder's id to the ids of the unread posts that its filters hide. */
        final SparseArray<TreeSet<Integer>> filtered = new SparseArray<>();

        Channel(long dialogId) {
            this.dialogId = dialogId;
        }

        String serialize() {
            final StringBuilder sb = new StringBuilder();
            sb.append(boundary).append(';').append(known).append(';').append(oldUnread).append(';');
            for (int i = 0; i < hidden.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(hidden.get(i)[0]).append('-').append(hidden.get(i)[1]);
            }
            sb.append(';').append(pending ? 1 : restored ? 2 : 0);
            return sb.toString();
        }

        static Channel parse(long dialogId, String value) {
            final String[] parts = value.split(";", -1);
            final Channel channel = new Channel(dialogId);
            channel.boundary = Integer.parseInt(parts[0]);
            channel.known = Integer.parseInt(parts[1]);
            channel.oldUnread = Integer.parseInt(parts[2]);
            if (!TextUtils.isEmpty(parts[3])) {
                for (String range : parts[3].split(",")) {
                    final int separator = range.indexOf('-');
                    channel.hidden.add(new int[]{Integer.parseInt(range.substring(0, separator)), Integer.parseInt(range.substring(separator + 1))});
                }
            }
            channel.dropOldest();
            channel.pending = parts.length > 4 ? "1".equals(parts[4]) : channel.boundary == 0 && channel.known == 0;
            channel.restored = parts.length > 4 && "2".equals(parts[4]);
            return channel;
        }

        /** Hidden posts at the very beginning of the feed's part of the channel are the same as posts before the boundary. */
        void dropOldest() {
            while (!hidden.isEmpty() && hidden.get(0)[0] <= boundary) {
                boundary = Math.max(boundary, hidden.remove(0)[1]);
            }
        }
    }

    /** Where the user stopped in a folder. Kept until the app restarts. */
    public static class Position {
        public final long dialogId;
        public final int messageId;
        public final int offset;

        public Position(long dialogId, int messageId, int offset) {
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.offset = offset;
        }
    }

    private final ArrayList<MessagesController.DialogFilter> folders = new ArrayList<>();
    private final LongSparseArray<Channel> channels = new LongSparseArray<>();
    private final HashMap<Integer, Position> positions = new HashMap<>();
    private final FeedFilters filters = new FeedFilters(this);
    private final FeedAppearance appearance = new FeedAppearance(this);
    /** Folder's id to the name of the file in {@link #getPhotosDir}. */
    private final SparseArray<String> photos = new SparseArray<>();
    private final LongSparseArray<Integer> topMessageIds = new LongSparseArray<>();
    private int openedFolderId;
    private int mainFolder;
    /** Where the hidden recommendations are among the other folders in the settings. */
    private int recommendationsPlace;
    private boolean counterEnabled = true;
    /** The folders whose unread posts are not in the counter. */
    private final HashSet<Integer> notCounted = new HashSet<>();
    /** Folder's id to its pinned posts, newest first. */
    private final SparseArray<ArrayList<Pin>> pins = new SparseArray<>();
    private final HashSet<Long> requestedDialogs = new HashSet<>();
    private final FeedRecommendations recommendations;
    private final FeedBackup backup;

    private FeedController(int num) {
        super(num);
        recommendations = new FeedRecommendations(this, num);
        backup = new FeedBackup(this, num);
        load();
        AndroidUtilities.runOnUIThread(() -> {
            getNotificationCenter().addObserver(this, NotificationCenter.updateInterfaces);
            getNotificationCenter().addObserver(this, NotificationCenter.dialogsNeedReload);
            getNotificationCenter().addObserver(this, NotificationCenter.dialogsUnreadCounterChanged);
            getNotificationCenter().addObserver(this, NotificationCenter.messagesRead);
            getNotificationCenter().addObserver(this, NotificationCenter.messagesDidLoad);
            getNotificationCenter().addObserver(this, NotificationCenter.loadingMessagesFailed);
            getNotificationCenter().addObserver(this, NotificationCenter.messagesDeleted);
            getNotificationCenter().addObserver(this, NotificationCenter.replaceMessagesObjects);
            loadChats();
            reconcile();
            if (ForegroundDetector.getInstance() == null || ForegroundDetector.getInstance().isForeground()) {
                recommendations.startChecking();
                backup.startChecking();
            }
            if (ForegroundDetector.getInstance() != null) {
                ForegroundDetector.getInstance().addListener(new ForegroundDetector.Listener() {
                    @Override
                    public void onBecameForeground() {
                        checkFilters();
                        recommendations.startChecking();
                        backup.startChecking();
                    }

                    @Override
                    public void onBecameBackground() {
                        recommendations.stopChecking();
                        backup.stopChecking();
                    }
                });
            }
        });
    }

    SharedPreferences getPreferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("feed" + currentAccount, Context.MODE_PRIVATE);
    }

    // storage

    /** The chat list is loaded page by page, and the channels of the feed may be far down in it. */
    private void loadChats() {
        final ArrayList<Long> ids = new ArrayList<>();
        for (int i = 0; i < channels.size(); i++) {
            if (getMessagesController().getChat(-channels.keyAt(i)) == null) {
                ids.add(-channels.keyAt(i));
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final ArrayList<TLGen_Chat> chats = getMessagesStorage().getChats(ids);
            AndroidUtilities.runOnUIThread(() -> {
                getMessagesController().putChats(chats, true);
                reconcile();
                getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated);
            });
        });
    }

    private void loadDialog(long dialogId) {
        if (!getMessagesController().dialogsLoaded || requestedDialogs.contains(dialogId)) {
            return;
        }
        final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
        if (chat == null || ChatObject.isNotInChat(chat)) {
            return;
        }
        requestedDialogs.add(dialogId);
        getMessagesController().loadUnknownDialog(getMessagesController().getInputPeer(dialogId), 0);
    }

    private void load() {
        final SharedPreferences preferences = getPreferences();
        recommendations.load();
        try {
            for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
                if (entry.getKey().startsWith(KEY_CHANNEL) && entry.getValue() instanceof String) {
                    final long dialogId = Long.parseLong(entry.getKey().substring(KEY_CHANNEL.length()));
                    channels.put(dialogId, Channel.parse(dialogId, (String) entry.getValue()));
                }
            }
            final String json = preferences.getString(KEY_FOLDERS, null);
            if (json != null) {
                final JSONArray array = new JSONArray(json);
                for (int i = 0; i < array.length(); i++) {
                    final JSONObject object = array.getJSONObject(i);
                    final MessagesController.DialogFilter folder = parseFolder(object);
                    folder.order = i;
                    final String photo = object.optString("photo");
                    if (!photo.isEmpty()) {
                        photos.put(folder.id, photo);
                    }
                    final JSONArray ids = object.getJSONArray("channels");
                    for (int a = 0; a < ids.length(); a++) {
                        final long dialogId = ids.getLong(a);
                        if (channels.indexOfKey(dialogId) >= 0) {
                            folder.alwaysShow.add(dialogId);
                        }
                    }
                    folders.add(folder);
                }
            }
            filters.load(preferences.getString(KEY_FILTERS, null));
            final String savedAppearance = preferences.getString(KEY_APPEARANCE, null);
            appearance.load(savedAppearance != null ? new JSONObject(savedAppearance) : null);
            openedFolderId = preferences.getInt(KEY_OPENED_FOLDER, 0);
            mainFolder = Math.max(MAIN_LAST_OPENED, preferences.getInt(KEY_MAIN_FOLDER, MAIN_LAST_OPENED)); // -1 and -2 were the leftmost and the rightmost ones
            recommendationsPlace = preferences.getInt(KEY_RECOMMENDATIONS_PLACE, 0);
            counterEnabled = preferences.getBoolean(KEY_COUNTER, true);
            setNotCounted(preferences.getString(KEY_NOT_COUNTED, Integer.toString(FeedRecommendations.FOLDER_ID)));
            loadPins(preferences.getString(KEY_PINS, null));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Without its photo and channels. */
    private static MessagesController.DialogFilter parseFolder(JSONObject object) throws Exception {
        final MessagesController.DialogFilter folder = new MessagesController.DialogFilter();
        folder.id = object.getInt("id");
        folder.name = object.getString("name");
        folder.color = object.optInt("color", -1);
        folder.title_noanimate = object.optBoolean("noanimate");
        final JSONArray entities = object.optJSONArray("entities");
        if (entities != null) {
            for (int a = 0; a < entities.length(); a++) {
                final SerializedData data = new SerializedData(Base64.decode(entities.getString(a), Base64.NO_WRAP));
                final TLRPC.MessageEntity entity = TLRPC.MessageEntity.TLdeserialize(data, data.readInt32(false), false);
                data.cleanup();
                if (entity != null) {
                    folder.entities.add(entity);
                }
            }
        }
        return folder;
    }

    private JSONArray serializeFolders() throws Exception {
        final JSONArray array = new JSONArray();
        for (int i = 0; i < folders.size(); i++) {
            final MessagesController.DialogFilter folder = folders.get(i);
            folder.order = i;
            final JSONObject object = new JSONObject();
            object.put("id", folder.id);
            object.put("name", folder.name);
            object.put("color", folder.color);
            object.put("noanimate", folder.title_noanimate);
            object.put("photo", photos.get(folder.id));
            final JSONArray entities = new JSONArray();
            for (TLRPC.MessageEntity entity : folder.entities) {
                final SerializedData data = new SerializedData();
                entity.serializeToStream(data);
                entities.put(Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP));
                data.cleanup();
            }
            object.put("entities", entities);
            final JSONArray ids = new JSONArray();
            for (long dialogId : folder.alwaysShow) {
                ids.put(dialogId);
            }
            object.put("channels", ids);
            array.put(object);
        }
        return array;
    }

    private void saveFolders() {
        try {
            getPreferences().edit().putString(KEY_FOLDERS, serializeFolders().toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void saveChannel(Channel channel) {
        getPreferences().edit().putString(KEY_CHANNEL + channel.dialogId, channel.serialize()).apply();
    }

    /** Logout: the feed belongs to the account that has left. */
    public void clear() {
        getPreferences().edit().clear().apply();
        AndroidUtilities.runOnUIThread(() -> {
            for (int i = 0; i < photos.size(); i++) {
                new File(getPhotosDir(), photos.valueAt(i)).delete();
            }
            photos.clear();
            folders.clear();
            channels.clear();
            positions.clear();
            topMessageIds.clear();
            requestedDialogs.clear();
            filters.clear();
            appearance.clear();
            openedFolderId = 0;
            mainFolder = MAIN_LAST_OPENED;
            recommendationsPlace = 0;
            counterEnabled = true;
            setNotCounted(Integer.toString(FeedRecommendations.FOLDER_ID));
            pins.clear();
            checkedPins.clear();
            recommendations.clear();
            backup.clear();
            getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated);
        });
    }

    // folders

    public ArrayList<MessagesController.DialogFilter> getFolders() {
        return folders;
    }

    @Nullable
    public MessagesController.DialogFilter getFolder(int id) {
        for (int i = 0; i < folders.size(); i++) {
            if (folders.get(i).id == id) {
                return folders.get(i);
            }
        }
        return null;
    }

    public int getNewFolderId() {
        int id = 1;
        for (int i = 0; i < folders.size(); i++) {
            if (folders.get(i).id != FeedRecommendations.FOLDER_ID) {
                id = Math.max(id, folders.get(i).id + 1);
            }
        }
        return id;
    }

    // the folder with the posts of similar channels: it has no channels chosen by the user

    public FeedRecommendations getRecommendations() {
        return recommendations;
    }

    /** The folders with the channels chosen by the user. */
    public ArrayList<MessagesController.DialogFilter> getOwnFolders() {
        final ArrayList<MessagesController.DialogFilter> result = new ArrayList<>(folders);
        result.remove(getFolder(FeedRecommendations.FOLDER_ID));
        return result;
    }

    public boolean hasRecommendations() {
        return getFolder(FeedRecommendations.FOLDER_ID) != null;
    }

    public void setRecommendationsEnabled(boolean enabled) {
        if (enabled == hasRecommendations()) {
            return;
        }
        if (enabled) {
            folders.add(Math.max(0, Math.min(recommendationsPlace, folders.size())), createRecommendationsFolder());
        } else {
            // the filters and the pinned posts wait for its return
            final MessagesController.DialogFilter folder = getFolder(FeedRecommendations.FOLDER_ID);
            setRecommendationsPlace(folders.indexOf(folder));
            folders.remove(folder);
            positions.remove(folder.id);
            if (mainFolder == folder.id) {
                setMainFolder(MAIN_LAST_OPENED);
            }
        }
        onFoldersChanged();
    }

    private static MessagesController.DialogFilter createRecommendationsFolder() {
        final MessagesController.DialogFilter folder = new MessagesController.DialogFilter();
        folder.id = FeedRecommendations.FOLDER_ID;
        folder.name = LocaleController.getString(R.string.FeedRecommendations);
        folder.color = -1;
        return folder;
    }

    private void setRecommendationsPlace(int place) {
        recommendationsPlace = place;
        getPreferences().edit().putInt(KEY_RECOMMENDATIONS_PLACE, place).apply();
    }

    /** The folders as they are in the settings: the recommendations are among them even when they are hidden. */
    public ArrayList<MessagesController.DialogFilter> getAllFolders() {
        final ArrayList<MessagesController.DialogFilter> result = new ArrayList<>(folders);
        if (!hasRecommendations()) {
            result.add(Math.max(0, Math.min(recommendationsPlace, result.size())), createRecommendationsFolder());
        }
        return result;
    }

    public void setFoldersOrder(ArrayList<Integer> ids) {
        if (!hasRecommendations()) {
            setRecommendationsPlace(ids.indexOf(FeedRecommendations.FOLDER_ID));
        }
        Collections.sort(folders, (a, b) -> Integer.compare(ids.indexOf(a.id), ids.indexOf(b.id)));
        onFoldersReordered();
    }

    /** The number of unread posts under the feed in the tabs of the main screen. */
    public boolean isCounterEnabled() {
        return counterEnabled;
    }

    public void setCounterEnabled(boolean enabled) {
        counterEnabled = enabled;
        getPreferences().edit().putBoolean(KEY_COUNTER, enabled).apply();
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    public boolean isFolderCounted(int folderId) {
        return !notCounted.contains(folderId);
    }

    /** Without any the counter is off, and shows the same as before when it is on again. */
    public void setCountedFolders(HashSet<Integer> folderIds) {
        for (MessagesController.DialogFilter folder : folderIds.isEmpty() ? new ArrayList<MessagesController.DialogFilter>() : getFolders()) {
            if (folderIds.contains(folder.id)) {
                notCounted.remove(folder.id);
            } else {
                notCounted.add(folder.id);
            }
        }
        saveNotCounted();
        setCounterEnabled(!folderIds.isEmpty());
    }

    private String getNotCounted() {
        final ArrayList<Integer> ids = new ArrayList<>(notCounted);
        Collections.sort(ids);
        return TextUtils.join(",", ids);
    }

    private void setNotCounted(String ids) {
        notCounted.clear();
        for (String id : ids.split(",")) {
            if (!id.isEmpty()) {
                notCounted.add(Integer.parseInt(id));
            }
        }
    }

    private void saveNotCounted() {
        getPreferences().edit().putString(KEY_NOT_COUNTED, getNotCounted()).apply();
    }

    /** Adds the folder or applies its changed name, colour and channels. */
    public void saveFolder(MessagesController.DialogFilter folder) {
        if (getFolder(folder.id) == null) {
            folders.add(folder);
        }
        onFoldersChanged();
    }

    public void removeFolder(MessagesController.DialogFilter folder) {
        folders.remove(folder);
        positions.remove(folder.id);
        filters.removeFolder(folder.id);
        appearance.removeFolder(folder.id);
        pins.remove(folder.id); // saved in onFoldersChanged
        if (mainFolder == folder.id) {
            setMainFolder(MAIN_LAST_OPENED);
        }
        deletePhoto(folder.id);
        // the next new folder may get the same id
        notCounted.remove(folder.id);
        saveNotCounted();
        recommendations.onFolderRemoved(folder.id);
        getPreferences().edit().remove(KEY_MEDIA_TABS + "_" + folder.id).remove(KEY_KNOWN_TABS + folder.id).remove(KEY_NO_SIMILAR + folder.id).apply();
        onFoldersChanged();
    }

    // a copy of the themes, see FeedBackup

    public FeedBackup getBackup() {
        return backup;
    }

    static int getThemesCount(JSONObject json) throws Exception {
        final JSONArray array = json.getJSONArray("themes");
        int count = 0;
        for (int i = 0; i < array.length(); i++) {
            if (array.getJSONObject(i).getInt("id") != FeedRecommendations.FOLDER_ID) {
                count++;
            }
        }
        return count;
    }

    /** Everything that the user has set. */
    JSONObject exportThemes() throws Exception {
        final JSONObject json = new JSONObject();
        json.put("themes", serializeFolders());
        json.put("filters", new JSONObject(filters.save()));
        json.put("appearance", appearance.save());
        json.put("pins", serializePins());
        json.put("main", mainFolder);
        json.put("recommendationsPlace", recommendationsPlace);
        json.put("counter", counterEnabled);
        json.put("notCounted", getNotCounted());
        json.put("tabs", getPreferences().getString(KEY_MEDIA_TABS, ""));
        final JSONObject folderTabs = new JSONObject();
        for (MessagesController.DialogFilter folder : getAllFolders()) {
            final String tabs = getPreferences().getString(KEY_MEDIA_TABS + "_" + folder.id, null);
            if (tabs != null) {
                folderTabs.put(Integer.toString(folder.id), tabs);
            }
        }
        json.put("folderTabs", folderTabs);
        json.put("recommendations", recommendations.exportSettings());
        final ArrayList<Long> hidden = recommendations.getHidden();
        Collections.sort(hidden);
        json.put("hiddenRecommendations", new JSONArray(hidden));
        return json;
    }

    /** What is needed to find the channels again, and where the feed's part of each begins. */
    JSONArray exportChannels() throws Exception {
        final HashSet<Long> ids = new HashSet<>(getPinnedChannels(FeedRecommendations.FOLDER_ID));
        ids.addAll(recommendations.getHidden());
        for (int i = 0; i < channels.size(); i++) {
            ids.add(channels.keyAt(i));
        }
        final JSONArray array = new JSONArray();
        for (long dialogId : ids) {
            final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
            final JSONObject object = new JSONObject();
            object.put("id", dialogId);
            object.put("hash", chat != null ? chat.access_hash : 0);
            if (chat != null) {
                object.put("title", chat.title);
            }
            final Channel channel = channels.get(dialogId);
            if (channel != null && !channel.pending) {
                object.put("state", channel.serialize());
            }
            array.put(object);
        }
        return array;
    }

    /** @return the number of the channels that are left out, null if the copy is broken: then nothing is changed */
    @Nullable
    Integer importThemes(JSONObject json) {
        final ArrayList<MessagesController.DialogFilter> added = new ArrayList<>();
        final HashMap<Integer, byte[]> pictures = new HashMap<>();
        final ArrayList<Channel> restored = new ArrayList<>();
        final HashMap<Integer, ArrayList<Pin>> restoredPins = new HashMap<>();
        final ArrayList<Long> hidden = new ArrayList<>();
        final HashSet<Long> skipped = new HashSet<>();
        final JSONObject filtersJson;
        try {
            // everything is read before anything is changed
            final JSONArray peers = json.getJSONArray("peers");
            final HashSet<Long> available = backup.getAvailable(peers);
            final JSONArray themes = json.getJSONArray("themes");
            final JSONObject photosJson = json.getJSONObject("photos");
            for (int i = 0; i < themes.length(); i++) {
                final MessagesController.DialogFilter folder = parseFolder(themes.getJSONObject(i));
                final JSONArray channelIds = themes.getJSONObject(i).getJSONArray("channels");
                for (int a = 0; a < channelIds.length(); a++) {
                    final long dialogId = channelIds.getLong(a);
                    if (available.contains(dialogId)) {
                        folder.alwaysShow.add(dialogId);
                    } else {
                        skipped.add(dialogId);
                    }
                }
                added.add(folder);
                final String picture = photosJson.optString(Integer.toString(folder.id));
                if (!picture.isEmpty()) {
                    pictures.put(folder.id, Base64.decode(picture, Base64.NO_WRAP));
                }
            }
            filtersJson = json.getJSONObject("filters");
            new FeedFilters(this).parse(filtersJson);
            for (int i = 0; i < peers.length(); i++) {
                final JSONObject peer = peers.getJSONObject(i);
                final long dialogId = peer.getLong("id");
                if (available.contains(dialogId) && channels.indexOfKey(dialogId) < 0 && peer.has("state")) {
                    final Channel channel = Channel.parse(dialogId, peer.getString("state"));
                    channel.restored = true;
                    restored.add(channel);
                }
            }
            final JSONArray pinsJson = json.getJSONArray("pins");
            for (int i = 0; i < pinsJson.length(); i++) {
                final JSONObject object = pinsJson.getJSONObject(i);
                final int folderId = object.getInt("folder");
                ArrayList<Pin> list = restoredPins.get(folderId);
                if (list == null) {
                    restoredPins.put(folderId, list = new ArrayList<>());
                }
                list.add(parsePin(object));
            }
            final JSONArray hiddenJson = json.getJSONArray("hiddenRecommendations");
            for (int i = 0; i < hiddenJson.length(); i++) {
                hidden.add(hiddenJson.getLong(i));
            }
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }

        for (int i = photos.size() - 1; i >= 0; i--) {
            deletePhoto(photos.keyAt(i));
        }
        final SharedPreferences.Editor editor = getPreferences().edit();
        for (MessagesController.DialogFilter folder : getAllFolders()) {
            editor.remove(KEY_MEDIA_TABS + "_" + folder.id).remove(KEY_KNOWN_TABS + folder.id).remove(KEY_NO_SIMILAR + folder.id);
        }
        editor.apply();
        folders.clear();
        positions.clear();
        pins.clear();
        filters.clear();
        folders.addAll(added);
        for (HashMap.Entry<Integer, byte[]> entry : pictures.entrySet()) {
            final String name = entry.getKey() + "_" + System.currentTimeMillis() + ".jpg";
            try (FileOutputStream stream = new FileOutputStream(new File(getPhotosDir(), name))) {
                stream.write(entry.getValue());
                photos.put(entry.getKey(), name);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        final HashSet<Long> used = new HashSet<>();
        for (int i = 0; i < folders.size(); i++) {
            used.addAll(folders.get(i).alwaysShow);
        }
        for (Channel channel : restored) {
            if (used.contains(channel.dialogId)) {
                channels.put(channel.dialogId, channel);
                requestedDialogs.remove(channel.dialogId);
                saveChannel(channel);
            }
        }
        try {
            filters.parse(filtersJson);
        } catch (Exception e) {
            FileLog.e(e); // it was read above
        }
        saveFilters();
        appearance.load(json.optJSONObject("appearance"));
        saveAppearance();
        recommendations.setHidden(hidden);
        for (HashMap.Entry<Integer, ArrayList<Pin>> entry : restoredPins.entrySet()) {
            for (Pin pin : entry.getValue()) {
                if (canPin(entry.getKey(), pin.dialogId)) {
                    addPin(entry.getKey(), pin);
                }
            }
        }
        savePins();
        setRecommendationsPlace(json.optInt("recommendationsPlace"));
        final int main = json.optInt("main", MAIN_LAST_OPENED);
        setMainFolder(getFolder(main) != null ? main : MAIN_LAST_OPENED);
        final SharedPreferences.Editor tabsEditor = getPreferences().edit();
        tabsEditor.putString(KEY_MEDIA_TABS, json.optString("tabs"));
        try {
            // not in the copies of the first version with them
            final JSONObject folderTabs = json.optJSONObject("folderTabs");
            for (Iterator<String> it = folderTabs != null ? folderTabs.keys() : Collections.emptyIterator(); it.hasNext(); ) {
                final String id = it.next();
                tabsEditor.putString(KEY_MEDIA_TABS + "_" + id, folderTabs.getString(id));
            }
            setNotCounted(json.optString("notCounted", Integer.toString(FeedRecommendations.FOLDER_ID)));
            final JSONObject settings = json.optJSONObject("recommendations");
            if (settings != null) {
                recommendations.importSettings(settings);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        tabsEditor.apply();
        saveNotCounted();
        setCounterEnabled(json.optBoolean("counter", true));
        onFoldersChanged();
        reconcile();
        getNotificationCenter().postNotificationName(NotificationCenter.feedPinsUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedAppearanceUpdated);
        return skipped.size();
    }

    private File getPhotosDir() {
        final File dir = new File(ApplicationLoader.getFilesDirFixed(), "feed_photos_" + currentAccount);
        dir.mkdirs();
        return dir;
    }

    @Nullable
    public File getFolderPhoto(int folderId) {
        final String name = photos.get(folderId);
        return name != null ? new File(getPhotosDir(), name) : null;
    }

    private static final long THEME_CHAT_ID = 3_000_000_000_000L;

    /** The page of a theme is the profile of a made-up channel, it is only in the memory. The ids of the real ones are smaller. */
    public static long getThemeChatId(int folderId) {
        return THEME_CHAT_ID + folderId;
    }

    public static boolean isThemeDialog(long dialogId) {
        return -dialogId >= THEME_CHAT_ID && !DialogObject.isEncryptedDialog(dialogId);
    }

    /** The photo as the ones of the chats: the file is where the loader looks for them. */
    public TLRPC.ChatPhoto getFolderChatPhoto(int folderId) {
        final File photo = getFolderPhoto(folderId);
        if (photo == null || !photo.exists()) {
            return new TLRPC.TL_chatPhotoEmpty();
        }
        final TLRPC.TL_fileLocationToBeDeprecated location = new TLRPC.TL_fileLocationToBeDeprecated();
        location.dc_id = Integer.MIN_VALUE;
        location.volume_id = Integer.MIN_VALUE;
        location.local_id = -1 - 0x40000000 - (photo.getName().hashCode() & 0x3fffffff);
        final File file = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), location.volume_id + "_" + location.local_id + ".jpg");
        if (file.length() != photo.length()) {
            try {
                AndroidUtilities.copyFile(photo, file);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        final TLRPC.TL_chatPhoto chatPhoto = new TLRPC.TL_chatPhoto();
        chatPhoto.photo_big = location;
        chatPhoto.photo_small = location;
        chatPhoto.photo_id = location.local_id;
        return chatPhoto;
    }

    /** Keeps a copy of the picture as the photo of the folder; without a picture the folder has no photo. Followed by {@link #saveFolder}. */
    public void setFolderPhoto(int folderId, @Nullable File picture) {
        deletePhoto(folderId);
        if (picture == null) {
            return;
        }
        // a new name every time: the images are cached by their paths
        final String name = folderId + "_" + System.currentTimeMillis() + ".jpg";
        try {
            if (AndroidUtilities.copyFile(picture, new File(getPhotosDir(), name))) {
                photos.put(folderId, name);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void deletePhoto(int folderId) {
        final File photo = getFolderPhoto(folderId);
        if (photo != null) {
            photo.delete();
            photos.remove(folderId);
        }
    }

    /** What is in the place of the photo: a circle with the first letter or emoji of the name. */
    public static void setFolderAvatar(AvatarDrawable drawable, int folderId, CharSequence name) {
        final StringBuilder symbol = new StringBuilder();
        final String[] words = name.toString().trim().split("\\s+");
        AvatarDrawable.getAvatarSymbols(words[0], null, null, symbol);
        drawable.setInfo(folderId, null, null, symbol.toString());
    }

    public void setFolderAvatar(BackupImageView imageView, AvatarDrawable drawable, int folderId, CharSequence name) {
        setFolderAvatar(imageView, drawable, folderId, name, "50_50");
    }

    public void setFolderAvatar(BackupImageView imageView, AvatarDrawable drawable, int folderId, CharSequence name, String filter) {
        setFolderAvatar(drawable, folderId, name);
        final File photo = getFolderPhoto(folderId);
        if (photo != null) {
            imageView.setImage(ImageLocation.getForPath(photo.getAbsolutePath()), filter, drawable, null);
        } else {
            imageView.setImageDrawable(drawable);
        }
    }

    /** On the home screen, as the ones of the chats: opens the feed at this folder. */
    public void installShortcut(MessagesController.DialogFilter folder) {
        try {
            final Intent intent = new Intent(ApplicationLoader.applicationContext, OpenChatReceiver.class);
            intent.putExtra("feedFolder", folder.id);
            intent.putExtra("currentAccount", currentAccount);
            intent.setAction("com.tmessages.openchat_feed" + folder.id);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);

            final int size = AndroidUtilities.dp(58);
            final Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bitmap);
            final File photo = getFolderPhoto(folder.id);
            final Bitmap photoBitmap = photo != null ? BitmapFactory.decodeFile(photo.getAbsolutePath()) : null;
            if (photoBitmap != null) {
                final float scale = size / (float) Math.min(photoBitmap.getWidth(), photoBitmap.getHeight());
                final Matrix matrix = new Matrix();
                matrix.setScale(scale, scale);
                matrix.postTranslate((size - photoBitmap.getWidth() * scale) / 2f, (size - photoBitmap.getHeight() * scale) / 2f);
                final BitmapShader shader = new BitmapShader(photoBitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                shader.setLocalMatrix(matrix);
                final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                paint.setShader(shader);
                canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint);
            } else {
                final AvatarDrawable avatarDrawable = new AvatarDrawable();
                setFolderAvatar(avatarDrawable, folder.id, folder.name);
                avatarDrawable.setBounds(0, 0, size, size);
                avatarDrawable.draw(canvas);
            }
            final Drawable logo = ApplicationLoader.applicationContext.getResources().getDrawable(R.drawable.book_logo);
            final int logoSize = AndroidUtilities.dp(15);
            final int logoLeft = size - logoSize - AndroidUtilities.dp(2);
            logo.setBounds(logoLeft, logoLeft, logoLeft + logoSize, logoLeft + logoSize);
            logo.draw(canvas);

            ShortcutManagerCompat.requestPinShortcut(ApplicationLoader.applicationContext,
                new ShortcutInfoCompat.Builder(ApplicationLoader.applicationContext, "feed_" + currentAccount + "_" + folder.id)
                    .setShortLabel(folder.name)
                    .setIntent(intent)
                    .setIcon(IconCompat.createWithBitmap(bitmap))
                    .build(), null);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // the tabs with the media on the pages of the folders

    private static final int[] MEDIA_TABS = {
        SharedMediaLayout.TAB_STORIES, SharedMediaLayout.TAB_PHOTOVIDEO, SharedMediaLayout.TAB_FILES, SharedMediaLayout.TAB_LINKS,
        SharedMediaLayout.TAB_AUDIO, SharedMediaLayout.TAB_VOICE, SharedMediaLayout.TAB_GIF, SharedMediaLayout.TAB_RECOMMENDED_CHANNELS
    };

    /** All of them, also the empty ones, in the order of the user. */
    public ArrayList<Integer> getMediaTabs(int folderId) {
        final ArrayList<Integer> tabs = new ArrayList<>();
        for (int tab : MEDIA_TABS) {
            if (tab == SharedMediaLayout.TAB_RECOMMENDED_CHANNELS || folderId != FeedRecommendations.FOLDER_ID) {
                tabs.add(tab);
            }
        }
        final ArrayList<Integer> result = new ArrayList<>();
        final String common = getPreferences().getString(KEY_MEDIA_TABS, ""); // of the versions with one order for all the folders
        for (String id : getPreferences().getString(KEY_MEDIA_TABS + "_" + folderId, common).split(",")) {
            final Integer tab = Utilities.parseInt(id);
            if (!id.isEmpty() && tabs.remove(tab)) {
                result.add(tab);
            }
        }
        result.addAll(tabs);
        return result;
    }

    /** @param tabs the shown ones: the others keep their places */
    public void setMediaTabs(int folderId, ArrayList<Integer> tabs) {
        final ArrayList<Integer> all = getMediaTabs(folderId);
        int index = 0;
        for (int i = 0; i < all.size(); i++) {
            if (tabs.contains(all.get(i))) {
                all.set(i, tabs.get(index++));
            }
        }
        getPreferences().edit().putString(KEY_MEDIA_TABS + "_" + folderId, TextUtils.join(",", all)).apply();
    }

    /** The tabs that were empty the last time, null if it is not known. */
    @Nullable
    public HashSet<Integer> getEmptyTabs(int folderId) {
        final String ids = getPreferences().getString(KEY_KNOWN_TABS + folderId, null);
        if (ids == null) {
            return null;
        }
        final HashSet<Integer> result = new HashSet<>();
        for (String id : ids.split(",")) {
            if (!id.isEmpty()) {
                result.add(Utilities.parseInt(id));
            }
        }
        return result;
    }

    public void setEmptyTabs(int folderId, HashSet<Integer> tabs) {
        getPreferences().edit().putString(KEY_KNOWN_TABS + folderId, TextUtils.join(",", tabs)).apply();
    }

    private String getChannelsKey(int folderId) {
        final ArrayList<Long> ids = new ArrayList<>(getChannels(folderId));
        Collections.sort(ids);
        return Utilities.MD5(TextUtils.join(",", ids));
    }

    /** Telegram has lately found no similar channels for any of the channels of the folder. */
    public boolean hasNoSimilarChannels(int folderId) {
        final String value = getPreferences().getString(KEY_NO_SIMILAR + folderId, null);
        final int separator = value != null ? value.indexOf('_') : -1;
        return separator > 0 && Math.abs(getConnectionsManager().getCurrentTime() - Utilities.parseInt(value.substring(0, separator))) < NO_SIMILAR_PERIOD &&
            value.substring(separator + 1).equals(getChannelsKey(folderId));
    }

    public void setNoSimilarChannels(int folderId, boolean none) {
        final SharedPreferences.Editor editor = getPreferences().edit();
        if (none) {
            editor.putString(KEY_NO_SIMILAR + folderId, getConnectionsManager().getCurrentTime() + "_" + getChannelsKey(folderId));
        } else {
            editor.remove(KEY_NO_SIMILAR + folderId);
        }
        editor.apply();
    }

    public void onFoldersReordered() {
        saveFolders();
        getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated);
    }

    public void addToFolder(MessagesController.DialogFilter folder, ArrayList<Long> dialogIds) {
        for (long dialogId : dialogIds) {
            if (!folder.alwaysShow.contains(dialogId)) {
                folder.alwaysShow.add(dialogId);
            }
        }
        onFoldersChanged();
    }

    public void removeFromFolder(MessagesController.DialogFilter folder, ArrayList<Long> dialogIds) {
        folder.alwaysShow.removeAll(dialogIds);
        onFoldersChanged();
    }

    private void onFoldersChanged() {
        final HashSet<Long> used = new HashSet<>();
        for (int i = 0; i < folders.size(); i++) {
            used.addAll(folders.get(i).alwaysShow);
        }
        for (int i = channels.size() - 1; i >= 0; i--) {
            final long dialogId = channels.keyAt(i);
            if (!used.contains(dialogId)) {
                channels.removeAt(i);
                getPreferences().edit().remove(KEY_CHANNEL + dialogId).apply();
            }
        }
        for (long dialogId : used) {
            if (channels.indexOfKey(dialogId) < 0) {
                final Channel channel = createChannel(dialogId);
                channels.put(dialogId, channel);
                saveChannel(channel);
            }
        }
        saveFolders();
        dropPinsOfRemovedChannels();
        checkFiltersAgain();
        getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    private Channel createChannel(long dialogId) {
        final Channel channel = new Channel(dialogId);
        if (getMessagesController().dialogs_dict.get(dialogId) == null) {
            channel.pending = true;
            requestedDialogs.remove(dialogId);
            loadDialog(dialogId);
        } else {
            setBoundary(channel);
        }
        return channel;
    }

    private void setBoundary(Channel channel) {
        final long dialogId = channel.dialogId;
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        final int readMax = getReadMax(dialogId);
        int top = dialog != null ? dialog.top_message : 0;
        final ArrayList<MessageObject> topMessages = getMessagesController().dialogMessage.get(dialogId);
        if (topMessages != null) {
            for (MessageObject message : topMessages) {
                if (message != null) {
                    top = Math.max(top, message.getId());
                }
            }
        }
        channel.boundary = Math.max(top, Math.max(readMax, 0));
        channel.known = channel.boundary;
        channel.oldUnread = dialog != null && readMax < channel.boundary ? dialog.unread_count : 0;
        channel.lastReadMax = readMax;
        channel.lastUnread = channel.oldUnread;
        channel.pending = false;
    }

    public static boolean canAdd(TLGen_Chat chat) {
        return ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isNotInChat(chat);
    }

    public boolean canAdd(long dialogId) {
        return dialogId < 0 && canAdd(getMessagesController().getChat(-dialogId));
    }

    /** A channel of the folder is still waiting for its place in the chat list to be loaded. */
    public boolean hasPendingChannels(int folderId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            return !recommendations.isReady();
        }
        final MessagesController.DialogFilter folder = getFolder(folderId);
        if (folder != null) {
            for (long dialogId : folder.alwaysShow) {
                final Channel channel = channels.get(dialogId);
                final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
                if (channel != null && channel.pending && (chat == null || !ChatObject.isNotInChat(chat))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Channels of the folder that the user is still subscribed to. */
    public ArrayList<Long> getChannels(int folderId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            return recommendations.getChannels();
        }
        final ArrayList<Long> result = new ArrayList<>();
        final MessagesController.DialogFilter folder = getFolder(folderId);
        if (folder != null) {
            for (long dialogId : folder.alwaysShow) {
                final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
                if (chat != null && !ChatObject.isNotInChat(chat) && channels.indexOfKey(dialogId) >= 0 && !channels.get(dialogId).pending) {
                    result.add(dialogId);
                }
            }
        }
        return result;
    }

    public int getOpenedFolderId() {
        if (getFolder(openedFolderId) == null) {
            openedFolderId = folders.isEmpty() ? 0 : folders.get(0).id;
        }
        return openedFolderId;
    }

    public void setOpenedFolderId(int id) {
        if (openedFolderId != id) {
            openedFolderId = id;
            getPreferences().edit().putInt(KEY_OPENED_FOLDER, id).apply();
        }
    }

    /** The feed always opens at this folder. */
    public boolean isMainFolder(int folderId) {
        return mainFolder != MAIN_LAST_OPENED && folderId == mainFolder;
    }

    public int getMainFolder() {
        return mainFolder;
    }

    public void setMainFolder(int value) {
        if (mainFolder != value) {
            mainFolder = value;
            getPreferences().edit().putInt(KEY_MAIN_FOLDER, value).apply();
        }
    }

    private int requestedFolderId;

    /** From a shortcut: the next time the feed is opened at this folder. */
    public void requestFolder(int id) {
        requestedFolderId = id;
    }

    public boolean isFolderRequested() {
        return requestedFolderId != 0;
    }

    public void onRequestedFolderOpened() {
        requestedFolderId = 0;
    }

    /** The user comes to the feed: it opens at the main folder. */
    public void openMainFolder() {
        if (requestedFolderId != 0 && getFolder(requestedFolderId) != null) {
            setOpenedFolderId(requestedFolderId);
        } else if (getFolder(mainFolder) != null) {
            setOpenedFolderId(mainFolder);
        }
    }

    @Nullable
    public Position getPosition(int folderId) {
        return positions.get(folderId);
    }

    public void setPosition(int folderId, @Nullable Position position) {
        if (position == null || getFolder(folderId) == null) {
            positions.remove(folderId);
        } else {
            positions.put(folderId, position);
        }
    }

    // posts

    public boolean isPostVisible(int folderId, long dialogId, int messageId) {
        return folderId == FeedRecommendations.FOLDER_ID ? recommendations.isPostVisible(dialogId, messageId) : isPostVisible(dialogId, messageId);
    }

    private boolean isPostVisible(long dialogId, int messageId) {
        final Channel channel = channels.get(dialogId);
        if (channel == null || channel.pending || messageId <= channel.boundary) {
            return false;
        }
        for (int i = channel.hidden.size() - 1; i >= 0; i--) {
            final int[] range = channel.hidden.get(i);
            if (messageId > range[1]) {
                return true;
            }
            if (messageId > range[0]) {
                return false;
            }
        }
        return true;
    }

    /** The nearest id after (before, if older) this one that is not among the hidden ranges: there is no need to load them. */
    public int skipHidden(long dialogId, int cursor, boolean older) {
        final Channel channel = channels.get(dialogId);
        if (channel != null) {
            for (int i = 0; i < channel.hidden.size(); i++) {
                final int[] range = channel.hidden.get(older ? channel.hidden.size() - 1 - i : i);
                if (older && cursor - 1 > range[0] && cursor - 1 <= range[1]) {
                    cursor = range[0] + 1;
                } else if (!older && cursor >= range[0] && cursor < range[1]) {
                    cursor = range[1];
                }
            }
        }
        return cursor;
    }

    /** Posts with this and smaller ids are not in the feed. */
    public int getBoundary(long dialogId) {
        final Channel channel = channels.get(dialogId);
        return channel != null && !channel.pending ? channel.boundary : Integer.MAX_VALUE - 1;
    }

    /** The feed's posts after this id are unread. */
    public int getReadBoundary(int folderId, long dialogId) {
        return folderId == FeedRecommendations.FOLDER_ID ? recommendations.getReadBoundary(dialogId) : getReadBoundary(dialogId);
    }

    private int getReadBoundary(long dialogId) {
        final Channel channel = channels.get(dialogId);
        return channel != null && !channel.pending ? Math.max(channel.boundary, channel.known) : Integer.MAX_VALUE - 1;
    }

    /** The user has seen a post in the feed: the channel is read up to it, as if it was seen in the channel. */
    public void onPostsRead(int folderId, long dialogId, int maxId, int maxDate, int count) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            recommendations.onPostsRead(dialogId, maxId);
            return;
        }
        final Channel channel = channels.get(dialogId);
        if (channel == null || channel.pending) {
            return;
        }
        reconcile(channel);
        // so are the posts that the filters hide between the shown ones
        final TreeSet<Integer> filtered = channel.filtered.get(folderId);
        if (filtered != null && maxId > channel.known) {
            count += filtered.subSet(channel.known, false, maxId, true).size();
        }
        // the unread posts from before the channel was added are read together with the new one, as in any channel
        count += channel.oldUnread;
        if (maxId > channel.known) {
            channel.known = maxId;
            channel.oldUnread = 0;
            channel.lastReadMax = maxId;
            saveChannel(channel);
        }
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        final boolean readNow = dialog != null && maxId >= dialog.top_message;
        getMessagesController().markDialogAsRead(dialogId, maxId, 0, maxDate, false, 0, Math.max(1, count), readNow, 0);
        if (dialog != null) {
            channel.lastUnread = dialog.unread_count;
        }
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    /** "Mark all as read" in the feed: the posts are read, and stay in the feed. */
    public void markFolderAsRead(int folderId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            recommendations.markAsRead();
            return;
        }
        final ArrayList<Long> dialogIds = getChannels(folderId);
        for (int i = 0; i < dialogIds.size(); i++) {
            final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogIds.get(i));
            if (dialog != null && dialog.unread_count > 0 && dialog.top_message > 0) {
                onPostsRead(folderId, dialog.id, dialog.top_message, dialog.last_message_date, dialog.unread_count);
            }
        }
    }

    /** The user is at the end of the feed: nothing in it is unread. */
    public void onEndReached(int folderId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            recommendations.markAsRead();
            return;
        }
        final ArrayList<Long> dialogIds = getChannels(folderId);
        for (int i = 0; i < dialogIds.size(); i++) {
            final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogIds.get(i));
            if (dialog != null && dialog.top_message > 0 && getUnreadCount(folderId, dialog.id) > 0) {
                onPostsRead(folderId, dialog.id, dialog.top_message, dialog.last_message_date, dialog.unread_count);
            }
        }
    }

    private int getReadMax(long dialogId) {
        Integer value = getMessagesController().dialogs_read_inbox_max.get(dialogId);
        if (value != null && value == Integer.MAX_VALUE) {
            value = null; // "everything", it is not a post's id
        }
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        return Math.max(value != null ? value : 0, dialog != null ? dialog.read_inbox_max_id : 0);
    }

    private void reconcile() {
        for (int i = 0; i < channels.size(); i++) {
            reconcile(channels.valueAt(i));
        }
        checkFilters();
    }

    /** Posts that became read without the feed were read in the channel, here or on another device: they leave the feed. */
    private void reconcile(Channel channel) {
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(channel.dialogId);
        if (dialog == null) {
            loadDialog(channel.dialogId);
            return;
        }
        if (channel.pending) {
            setBoundary(channel);
            saveChannel(channel);
            AndroidUtilities.runOnUIThread(() -> getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated));
            return;
        }
        final int readMax = getReadMax(channel.dialogId);
        if (channel.restored) {
            channel.restored = false;
            channel.known = Math.max(channel.known, readMax);
            channel.oldUnread = readMax < channel.boundary ? channel.oldUnread : 0;
            channel.lastReadMax = readMax;
            channel.lastUnread = dialog.unread_count;
            saveChannel(channel);
            return;
        }
        if (channel.lastReadMax >= 0 && readMax > channel.lastReadMax && channel.oldUnread > 0) {
            channel.oldUnread = Math.max(0, channel.oldUnread - Math.max(0, channel.lastUnread - dialog.unread_count));
            saveChannel(channel);
        }
        channel.lastReadMax = readMax;
        channel.lastUnread = dialog.unread_count;
        if (readMax <= channel.known) {
            return;
        }
        final int from = channel.known;
        final int last = channel.hidden.size() - 1;
        if (last >= 0 && channel.hidden.get(last)[1] >= from) {
            channel.hidden.get(last)[1] = readMax;
        } else {
            channel.hidden.add(new int[]{from, readMax});
        }
        channel.dropOldest();
        channel.known = readMax;
        channel.oldUnread = 0;
        saveChannel(channel);
        getNotificationCenter().postNotificationName(NotificationCenter.feedPostsHidden, channel.dialogId, from, readMax);
    }

    // counters

    private int getUnreadCount(int folderId, long dialogId) {
        final Channel channel = channels.get(dialogId);
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        if (channel == null || channel.pending || dialog == null || ChatObject.isNotInChat(getMessagesController().getChat(-dialogId))) {
            return 0;
        }
        final int readBoundary = getReadBoundary(dialogId);
        if (dialog.top_message > 0 && dialog.top_message <= readBoundary) {
            return 0;
        }
        int count = dialog.unread_count - (getReadMax(dialogId) < channel.boundary ? channel.oldUnread : 0);
        final TreeSet<Integer> filtered = channel.filtered.get(folderId);
        if (filtered != null) {
            count -= filtered.tailSet(readBoundary, false).size();
        }
        return Math.max(0, count);
    }

    public int getFolderUnreadCount(int folderId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            return hasRecommendations() ? recommendations.getUnreadCount() : 0;
        }
        int count = 0;
        for (long dialogId : getChannels(folderId)) {
            count += getUnreadCount(folderId, dialogId);
        }
        return count;
    }

    /** Of the folders in the counter. A channel in several of them counts once, as the folder that hides the fewest of its posts shows it. */
    public int getUnreadCount() {
        int count = hasRecommendations() && isFolderCounted(FeedRecommendations.FOLDER_ID) ? getFolderUnreadCount(FeedRecommendations.FOLDER_ID) : 0;
        for (int i = 0; i < channels.size(); i++) {
            final long dialogId = channels.keyAt(i);
            int channelCount = 0;
            for (int a = 0; a < folders.size(); a++) {
                if (isFolderCounted(folders.get(a).id) && folders.get(a).alwaysShow.contains(dialogId)) {
                    channelCount = Math.max(channelCount, getUnreadCount(folders.get(a).id, dialogId));
                }
            }
            count += channelCount;
        }
        return count;
    }

    // look

    public FeedAppearance getAppearance() {
        return appearance;
    }

    void saveAppearance() {
        try {
            getPreferences().edit().putString(KEY_APPEARANCE, appearance.save().toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    void onAppearanceChanged() {
        saveAppearance();
        getNotificationCenter().postNotificationName(NotificationCenter.feedAppearanceUpdated);
    }

    // filters

    public FeedFilters getFilters() {
        return filters;
    }

    /** The folder's filters hide this post. */
    public boolean isPostFiltered(int folderId, MessageObject message) {
        return filters.isHidden(folderId, message) && !isPinned(folderId, message);
    }

    // pinned posts: they are pinned in a folder of the feed, on this device only, and have nothing to do with the pinned
    // messages of the channels

    public static class Pin {
        final long dialogId;
        final int messageId;
        final int date;
        final long groupId;
        /** Null until it is loaded. */
        @Nullable
        MessageObject message;

        Pin(long dialogId, int messageId, int date, long groupId) {
            this.dialogId = dialogId;
            this.messageId = messageId;
            this.date = date;
            this.groupId = groupId;
        }

        boolean isOf(MessageObject message) {
            return dialogId == message.getDialogId() && (messageId == message.getId() || groupId != 0 && groupId == message.getGroupId());
        }
    }

    /** The order of the posts in the feed. */
    public static int comparePosts(int dateA, long dialogIdA, int idA, int dateB, long dialogIdB, int idB) {
        if (dateA != dateB) {
            return Integer.compare(dateA, dateB);
        }
        return dialogIdA != dialogIdB ? Long.compare(dialogIdA, dialogIdB) : Integer.compare(idA, idB);
    }

    private void loadPins(@Nullable String json) throws Exception {
        if (json == null) {
            return;
        }
        final JSONArray array = new JSONArray(json);
        for (int i = 0; i < array.length(); i++) {
            final JSONObject object = array.getJSONObject(i);
            final int folderId = object.getInt("folder");
            if (getFolder(folderId) != null || folderId == FeedRecommendations.FOLDER_ID) {
                addPin(folderId, parsePin(object));
            }
        }
    }

    private static Pin parsePin(JSONObject object) throws Exception {
        return new Pin(object.getLong("dialog"), object.getInt("id"), object.getInt("date"), object.optLong("group"));
    }

    private JSONArray serializePins() throws Exception {
        final JSONArray array = new JSONArray();
        for (int i = 0; i < pins.size(); i++) {
            for (Pin pin : pins.valueAt(i)) {
                final JSONObject object = new JSONObject();
                object.put("folder", pins.keyAt(i));
                object.put("dialog", pin.dialogId);
                object.put("id", pin.messageId);
                object.put("date", pin.date);
                object.put("group", pin.groupId);
                array.put(object);
            }
        }
        return array;
    }

    private void savePins() {
        try {
            getPreferences().edit().putString(KEY_PINS, serializePins().toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void addPin(int folderId, Pin pin) {
        ArrayList<Pin> list = pins.get(folderId);
        if (list == null) {
            pins.put(folderId, list = new ArrayList<>());
        }
        int index = 0;
        while (index < list.size()) {
            final Pin other = list.get(index);
            final int order = comparePosts(pin.date, pin.dialogId, pin.messageId, other.date, other.dialogId, other.messageId);
            if (order == 0) {
                return;
            } else if (order > 0) {
                break;
            }
            index++;
        }
        list.add(index, pin);
    }

    private void onPinsChanged() {
        savePins();
        getNotificationCenter().postNotificationName(NotificationCenter.feedPinsUpdated);
    }

    @Nullable
    private Pin findPin(int folderId, MessageObject message) {
        final ArrayList<Pin> list = pins.get(folderId);
        for (int i = 0; list != null && i < list.size(); i++) {
            if (list.get(i).isOf(message)) {
                return list.get(i);
            }
        }
        return null;
    }

    public boolean isPinned(int folderId, MessageObject message) {
        return findPin(folderId, message) != null;
    }

    /** @param message the post, or the first one of an album */
    public void pin(int folderId, MessageObject message) {
        if (getFolder(folderId) == null || isPinned(folderId, message)) {
            return;
        }
        final Pin pin = new Pin(message.getDialogId(), message.getId(), message.messageOwner.date, message.getGroupId());
        pin.message = message;
        checkedPins.add(pin.dialogId + "_" + pin.messageId); // it has just come
        addPin(folderId, pin);
        onPinsChanged();
    }

    /** @return what was unpinned, to pin it back by {@link #restorePins} */
    public ArrayList<Pin> unpin(int folderId, MessageObject message) {
        final ArrayList<Pin> removed = new ArrayList<>();
        final Pin pin = findPin(folderId, message);
        if (pin != null) {
            removed.add(pin);
            pins.get(folderId).remove(pin);
            onPinsChanged();
        }
        return removed;
    }

    public ArrayList<Pin> unpinAll(int folderId) {
        final ArrayList<Pin> removed = new ArrayList<>();
        final ArrayList<Pin> list = pins.get(folderId);
        if (list != null) {
            removed.addAll(list);
            pins.remove(folderId);
            onPinsChanged();
        }
        return removed;
    }

    ArrayList<Pin> getPins(int folderId) {
        final ArrayList<Pin> list = pins.get(folderId);
        return list != null ? list : new ArrayList<>();
    }

    ArrayList<Long> getPinnedChannels(int folderId) {
        final ArrayList<Long> result = new ArrayList<>();
        for (Pin pin : getPins(folderId)) {
            if (!result.contains(pin.dialogId)) {
                result.add(pin.dialogId);
            }
        }
        return result;
    }

    ArrayList<Pin> unpinChannel(int folderId, long dialogId) {
        final ArrayList<Pin> removed = new ArrayList<>();
        for (Pin pin : getPins(folderId)) {
            if (pin.dialogId == dialogId) {
                removed.add(pin);
            }
        }
        if (!removed.isEmpty()) {
            pins.get(folderId).removeAll(removed);
            onPinsChanged();
        }
        return removed;
    }

    private boolean canPin(int folderId, long dialogId) {
        if (folderId == FeedRecommendations.FOLDER_ID) {
            return !recommendations.isHidden(dialogId);
        }
        final MessagesController.DialogFilter folder = getFolder(folderId);
        return folder != null && folder.alwaysShow.contains(dialogId);
    }

    public void restorePins(int folderId, ArrayList<Pin> removed) {
        for (int i = 0; i < removed.size(); i++) {
            if (canPin(folderId, removed.get(i).dialogId)) {
                addPin(folderId, removed.get(i));
            }
        }
        onPinsChanged();
    }

    /** The pinned posts of the folder that are loaded, newest first. The others follow with {@link NotificationCenter#feedPinsUpdated}. */
    public ArrayList<MessageObject> getPinnedPosts(int folderId) {
        final ArrayList<MessageObject> result = new ArrayList<>();
        final ArrayList<Pin> list = pins.get(folderId);
        if (list == null || list.isEmpty()) {
            return result;
        }
        final ArrayList<Long> dialogIds = getChannels(folderId);
        for (int i = 0; i < list.size(); i++) {
            final Pin pin = list.get(i);
            if (!dialogIds.contains(pin.dialogId)) {
                continue;
            }
            if (pin.message != null) {
                result.add(pin.message);
            }
            if (checkedPins.add(pin.dialogId + "_" + pin.messageId)) {
                pinsToCheck.add(pin);
            }
        }
        if (!pinsToCheck.isEmpty()) {
            checkPins(new ArrayList<>(pinsToCheck));
            pinsToCheck.clear();
        }
        return result;
    }

    private void dropPinsOfRemovedChannels() {
        boolean changed = false;
        for (int i = pins.size() - 1; i >= 0; i--) {
            final int folderId = pins.keyAt(i);
            if (getFolder(folderId) == null && folderId != FeedRecommendations.FOLDER_ID) {
                pins.removeAt(i);
                changed = true;
                continue;
            }
            final ArrayList<Pin> list = pins.valueAt(i);
            for (int a = list.size() - 1; a >= 0; a--) {
                if (!canPin(folderId, list.get(a).dialogId)) {
                    list.remove(a);
                    changed = true;
                }
            }
        }
        savePins();
        if (changed) {
            getNotificationCenter().postNotificationName(NotificationCenter.feedPinsUpdated);
        }
    }

    private boolean removePins(long dialogId, ArrayList<Integer> messageIds) {
        boolean changed = false;
        for (int i = 0; i < pins.size(); i++) {
            final ArrayList<Pin> list = pins.valueAt(i);
            for (int a = list.size() - 1; a >= 0; a--) {
                if (list.get(a).dialogId == dialogId && messageIds.contains(list.get(a).messageId)) {
                    list.remove(a);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private boolean setPinnedMessage(MessageObject message) {
        boolean changed = false;
        for (int i = 0; i < pins.size(); i++) {
            for (Pin pin : pins.valueAt(i)) {
                if (pin.dialogId == message.getDialogId() && pin.messageId == message.getId()) {
                    pin.message = message;
                    changed = true;
                }
            }
        }
        return changed;
    }

    // Only the ids are stored. The posts are taken from the device at once, and then, once in a launch, from the server:
    // the device may lack them, or not know that a post was changed or deleted.

    private final HashSet<String> checkedPins = new HashSet<>();
    private final ArrayList<Pin> pinsToCheck = new ArrayList<>();

    private void checkPins(ArrayList<Pin> list) {
        final LongSparseArray<ArrayList<Integer>> ids = new LongSparseArray<>();
        for (int i = 0; i < list.size(); i++) {
            ArrayList<Integer> channelIds = ids.get(list.get(i).dialogId);
            if (channelIds == null) {
                ids.put(list.get(i).dialogId, channelIds = new ArrayList<>());
            }
            channelIds.add(list.get(i).messageId);
        }
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final ArrayList<TLRPC.Message> messages = new ArrayList<>();
            final ArrayList<TLGen_User> users = new ArrayList<>();
            final ArrayList<TLGen_Chat> chats = new ArrayList<>();
            final ArrayList<Long> usersToLoad = new ArrayList<>();
            final ArrayList<Long> chatsToLoad = new ArrayList<>();
            SQLiteCursor cursor = null;
            try {
                for (int i = 0; i < ids.size(); i++) {
                    cursor = getMessagesStorage().getDatabase().queryFinalized("SELECT data, mid, date FROM messages_v2 WHERE uid = " + ids.keyAt(i) + " AND mid IN (" + TextUtils.join(",", ids.valueAt(i)) + ")");
                    while (cursor.next()) {
                        final NativeByteBuffer data = cursor.byteBufferValue(0);
                        if (data != null) {
                            final TLRPC.Message message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                            if (message != null) {
                                message.readAttachPath(data, getUserConfig().clientUserId);
                                message.id = cursor.intValue(1);
                                message.date = cursor.intValue(2);
                                message.dialog_id = ids.keyAt(i);
                                MessagesStorage.addUsersAndChatsFromMessage(message, usersToLoad, chatsToLoad, null);
                                messages.add(message);
                            }
                            data.reuse();
                        }
                    }
                    cursor.dispose();
                    cursor = null;
                }
                if (!usersToLoad.isEmpty()) {
                    getMessagesStorage().getUsersInternal(usersToLoad, users);
                }
                if (!chatsToLoad.isEmpty()) {
                    getMessagesStorage().getChatsInternal(TextUtils.join(",", chatsToLoad), chats);
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                getMessagesController().putUsers(users, true);
                getMessagesController().putChats(chats, true);
                onPinsLoaded(messages);
                for (int i = 0; i < ids.size(); i++) {
                    requestPins(ids.keyAt(i), ids.valueAt(i));
                }
            });
        });
    }

    private void onPinsLoaded(ArrayList<TLRPC.Message> messages) {
        boolean changed = false;
        for (int i = 0; i < messages.size(); i++) {
            changed |= setPinnedMessage(new MessageObject(currentAccount, messages.get(i), false, true));
        }
        if (changed) {
            getNotificationCenter().postNotificationName(NotificationCenter.feedPinsUpdated);
        }
    }

    private void requestPins(long dialogId, ArrayList<Integer> messageIds) {
        final TLMethod_channels_getMessages req = new TLMethod_channels_getMessages();
        req.channel = getMessagesController().getInputChannel(-dialogId);
        req.id = MessagesController.getInputMessages(messageIds);
        getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLGen_messages_Messages)) {
                for (int i = 0; i < messageIds.size(); i++) {
                    checkedPins.remove(dialogId + "_" + messageIds.get(i)); // the next opening of the folder tries again
                }
                return;
            }
            final TLGen_messages_Messages result = (TLGen_messages_Messages) response;
            getMessagesStorage().putUsersAndChats(result.users, result.chats, true, true);
            getMessagesController().putUsers(result.users, false);
            getMessagesController().putChats(result.chats, false);
            final ArrayList<TLRPC.Message> messages = new ArrayList<>();
            final ArrayList<Integer> deleted = new ArrayList<>();
            for (int i = 0; i < result.messages.size(); i++) {
                final TLRPC.Message message = result.messages.get(i);
                if (message instanceof TLRPC.TL_messageEmpty) {
                    deleted.add(message.id);
                } else {
                    message.dialog_id = dialogId;
                    messages.add(message);
                }
            }
            if (removePins(dialogId, deleted)) {
                onPinsChanged();
            }
            onPinsLoaded(messages);
        }));
    }

    void saveFilters() {
        getPreferences().edit().putString(KEY_FILTERS, filters.save()).apply();
    }

    void onFiltersChanged() {
        saveFilters();
        recommendations.onFiltersChanged();
        checkFiltersAgain();
        getNotificationCenter().postNotificationName(NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    public int getTopMessageId(long dialogId) {
        final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        return Math.max(dialog != null ? dialog.top_message : 0, topMessageIds.get(dialogId, 0));
    }

    /** A channel's history was replaced by a newer one: the chat list learns about its last post a little later than the feed. */
    public void setTopMessageId(long dialogId, int messageId) {
        topMessageIds.put(dialogId, messageId);
    }

    private void checkFiltersAgain() {
        for (int i = 0; i < channels.size(); i++) {
            final Channel channel = channels.valueAt(i);
            channel.filterChecked = 0;
            channel.filterCheckedCount = 0;
            channel.filtered.clear();
        }
        filterCheck = null;
        AndroidUtilities.cancelRunOnUIThread(checkFiltersRunnable);
        AndroidUtilities.runOnUIThread(checkFiltersRunnable, FILTER_CHECK_DELAY);
    }

    // Telegram counts unread posts by itself, without the posts at hand. To take the hidden ones off the counter they are
    // looked through here, one channel after another: from the device, and from the server where the device lacks them.

    private static final int FILTER_CHECK_PAGE = 50;
    private static final int FILTER_CHECK_LIMIT = 1000;
    private static final int FILTER_CHECK_DELAY = 300;

    private static class FilterCheck {
        final Channel channel;
        final int index;
        final int top;
        final boolean cache;

        FilterCheck(Channel channel, int index, int top, boolean cache) {
            this.channel = channel;
            this.index = index;
            this.top = top;
            this.cache = cache;
        }
    }

    private final Runnable checkFiltersRunnable = this::checkFilters;
    private final int filterCheckGuid = ConnectionsManager.generateClassGuid();
    private int filterCheckIndex = 1;
    private FilterCheck filterCheck;

    private void checkFilters() {
        if (filterCheck != null || channels.isEmpty() || ForegroundDetector.getInstance() != null && ForegroundDetector.getInstance().isBackground()) {
            return; // nobody sees the counters in the background: the posts are looked through on return
        }
        for (int i = 0; i < channels.size(); i++) {
            final Channel channel = channels.valueAt(i);
            final TLGen_Dialog dialog = getMessagesController().dialogs_dict.get(channel.dialogId);
            if (channel.pending || dialog == null || dialog.unread_count <= 0 || channel.filterCheckedCount >= FILTER_CHECK_LIMIT ||
                    dialog.top_message <= Math.max(channel.filterChecked, getReadBoundary(channel.dialogId)) || !hasFilters(channel.dialogId) ||
                    ChatObject.isNotInChat(getMessagesController().getChat(-channel.dialogId))) {
                continue;
            }
            startFilterCheck(channel, dialog.top_message, true);
            return;
        }
    }

    private boolean hasFilters(long dialogId) {
        for (int i = 0; i < folders.size(); i++) {
            if (folders.get(i).alwaysShow.contains(dialogId) && filters.isActive(folders.get(i).id)) {
                return true;
            }
        }
        return false;
    }

    private void startFilterCheck(Channel channel, int top, boolean cache) {
        filterCheck = new FilterCheck(channel, filterCheckIndex++, top, cache);
        final int from = Math.max(1, Math.max(channel.filterChecked, getReadBoundary(channel.dialogId)));
        getMessagesController().loadMessages(channel.dialogId, 0, false, FILTER_CHECK_PAGE, from, 0, cache, 0, filterCheckGuid, 1, 0, 0, 0, 0, filterCheck.index, false);
    }

    private void onFilterCheckLoaded(ArrayList<MessageObject> messages) {
        final FilterCheck check = filterCheck;
        final Channel channel = check.channel;
        filterCheck = null;
        if (channels.get(channel.dialogId) != channel) {
            checkFilters();
            return;
        }
        final int from = Math.max(channel.filterChecked, getReadBoundary(channel.dialogId));
        int last = from;
        for (int i = 0; i < messages.size(); i++) {
            last = Math.max(last, messages.get(i).getId());
        }
        if (last == from) {
            if (check.cache) {
                startFilterCheck(channel, check.top, false); // the device has nothing more here, the server may have
                return;
            }
            last = check.top;
        }
        boolean changed = false;
        for (int i = 0; i < folders.size(); i++) {
            final int folderId = folders.get(i).id;
            if (!folders.get(i).alwaysShow.contains(channel.dialogId) || !filters.isActive(folderId)) {
                continue;
            }
            TreeSet<Integer> filtered = channel.filtered.get(folderId);
            if (filtered == null) {
                channel.filtered.put(folderId, filtered = new TreeSet<>());
            }
            // the text of an album is on one of its photos: the second pass finds the others
            for (int pass = 0; pass < 2; pass++) {
                for (int a = 0; a < messages.size(); a++) {
                    final MessageObject message = messages.get(a);
                    if (message.getId() > from && !message.isOut() && !(message.messageOwner instanceof TLRPC.TL_messageService) && filters.isHidden(folderId, message)) {
                        changed |= filtered.add(message.getId());
                    }
                }
            }
        }
        channel.filterChecked = last;
        channel.filterCheckedCount += messages.size();
        if (changed) {
            getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
        }
        if (check.cache) {
            checkFilters();
        } else {
            AndroidUtilities.cancelRunOnUIThread(checkFiltersRunnable);
            AndroidUtilities.runOnUIThread(checkFiltersRunnable, FILTER_CHECK_DELAY);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (channels.isEmpty() && !hasRecommendations()) {
            return;
        }
        if (id == NotificationCenter.messagesDeleted) {
            if (pins.size() > 0 && !(Boolean) args[2] && removePins(-(Long) args[1], (ArrayList<Integer>) args[0])) {
                onPinsChanged();
            }
            return;
        }
        if (id == NotificationCenter.replaceMessagesObjects) {
            boolean changed = false;
            final ArrayList<MessageObject> messages = (ArrayList<MessageObject>) args[1];
            for (int i = 0; pins.size() > 0 && i < messages.size(); i++) {
                changed |= setPinnedMessage(messages.get(i));
            }
            if (changed) {
                getNotificationCenter().postNotificationName(NotificationCenter.feedPinsUpdated);
            }
            return;
        }
        if (id == NotificationCenter.messagesDidLoad) {
            if ((Integer) args[10] == filterCheckGuid && filterCheck != null && (Integer) args[11] == filterCheck.index) {
                onFilterCheckLoaded((ArrayList<MessageObject>) args[2]);
            }
            return;
        }
        if (id == NotificationCenter.loadingMessagesFailed) {
            if ((Integer) args[0] == filterCheckGuid && filterCheck != null) {
                // the channel stays as it is until something in the chat list changes
                filterCheck.channel.filterChecked = filterCheck.top;
                filterCheck = null;
                AndroidUtilities.cancelRunOnUIThread(checkFiltersRunnable);
                AndroidUtilities.runOnUIThread(checkFiltersRunnable, FILTER_CHECK_DELAY);
            }
            return;
        }
        if (id == NotificationCenter.updateInterfaces && ((Integer) args[0] & MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE) == 0) {
            return;
        }
        reconcile();
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }
}
