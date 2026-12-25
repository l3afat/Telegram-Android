package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;
import android.util.Base64;

import androidx.annotation.Nullable;
import androidx.collection.LongSparseArray;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/**
 * Folders of the feed ("Лента") and what is known about their channels. All of it lives only on this device.
 * Posts are never copied: a channel stores the id of its last post at the moment it was added (older posts are not part
 * of the feed) and the ranges of ids that were read outside the feed (they left the feed). Everything else is Telegram's own data.
 */
public class FeedController extends BaseController implements NotificationCenter.NotificationCenterDelegate {

    private static final String KEY_FOLDERS = "folders";
    private static final String KEY_CHANNEL = "channel_";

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

        // not stored, see updateOldUnread
        int lastReadMax = -1;
        int lastUnread;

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
            return channel;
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
    private int openedFolderId;

    private FeedController(int num) {
        super(num);
        load();
        AndroidUtilities.runOnUIThread(() -> {
            getNotificationCenter().addObserver(this, NotificationCenter.updateInterfaces);
            getNotificationCenter().addObserver(this, NotificationCenter.dialogsNeedReload);
            getNotificationCenter().addObserver(this, NotificationCenter.dialogsUnreadCounterChanged);
            getNotificationCenter().addObserver(this, NotificationCenter.messagesRead);
            reconcile();
        });
    }

    private SharedPreferences getPreferences() {
        return ApplicationLoader.applicationContext.getSharedPreferences("feed" + currentAccount, Context.MODE_PRIVATE);
    }

    // storage

    private void load() {
        final SharedPreferences preferences = getPreferences();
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
                    final MessagesController.DialogFilter folder = new MessagesController.DialogFilter();
                    folder.id = object.getInt("id");
                    folder.name = object.getString("name");
                    folder.color = object.optInt("color", -1);
                    folder.title_noanimate = object.optBoolean("noanimate");
                    folder.order = i;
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
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void saveFolders() {
        try {
            final JSONArray array = new JSONArray();
            for (int i = 0; i < folders.size(); i++) {
                final MessagesController.DialogFilter folder = folders.get(i);
                folder.order = i;
                final JSONObject object = new JSONObject();
                object.put("id", folder.id);
                object.put("name", folder.name);
                object.put("color", folder.color);
                object.put("noanimate", folder.title_noanimate);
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
            getPreferences().edit().putString(KEY_FOLDERS, array.toString()).apply();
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
            folders.clear();
            channels.clear();
            positions.clear();
            openedFolderId = 0;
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
            id = Math.max(id, folders.get(i).id + 1);
        }
        return id;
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
        onFoldersChanged();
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
        getNotificationCenter().postNotificationName(NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    private Channel createChannel(long dialogId) {
        final Channel channel = new Channel(dialogId);
        final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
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
        return channel;
    }

    public static boolean canAdd(TLRPC.Chat chat) {
        return ChatObject.isChannelAndNotMegaGroup(chat) && !ChatObject.isNotInChat(chat);
    }

    public boolean canAdd(long dialogId) {
        return dialogId < 0 && canAdd(getMessagesController().getChat(-dialogId));
    }

    /** Channels of the folder that the user is still subscribed to. */
    public ArrayList<Long> getChannels(int folderId) {
        final ArrayList<Long> result = new ArrayList<>();
        final MessagesController.DialogFilter folder = getFolder(folderId);
        if (folder != null) {
            for (long dialogId : folder.alwaysShow) {
                final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
                if (chat != null && !ChatObject.isNotInChat(chat) && channels.indexOfKey(dialogId) >= 0) {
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
        openedFolderId = id;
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

    public boolean isPostVisible(long dialogId, int messageId) {
        final Channel channel = channels.get(dialogId);
        if (channel == null || messageId <= channel.boundary) {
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

    /** Posts with this and smaller ids are not in the feed. */
    public int getBoundary(long dialogId) {
        final Channel channel = channels.get(dialogId);
        return channel != null ? channel.boundary : Integer.MAX_VALUE - 1;
    }

    /** The feed's posts after this id are unread. */
    public int getReadBoundary(long dialogId) {
        final Channel channel = channels.get(dialogId);
        return channel != null ? Math.max(channel.boundary, channel.known) : Integer.MAX_VALUE - 1;
    }

    /** The user has seen a post in the feed: the channel is read up to it, as if it was seen in the channel. */
    public void onPostsRead(long dialogId, int maxId, int maxDate, int count) {
        final Channel channel = channels.get(dialogId);
        if (channel == null) {
            return;
        }
        reconcile(channel);
        // the unread posts from before the channel was added are read together with the new one, as in any channel
        count += channel.oldUnread;
        if (maxId > channel.known) {
            channel.known = maxId;
            channel.oldUnread = 0;
            channel.lastReadMax = maxId;
            saveChannel(channel);
        }
        final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        final boolean readNow = dialog != null && maxId >= dialog.top_message;
        getMessagesController().markDialogAsRead(dialogId, maxId, 0, maxDate, false, 0, Math.max(1, count), readNow, 0);
        if (dialog != null) {
            channel.lastUnread = dialog.unread_count;
        }
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    /** "Mark all as read" in the feed: the posts are read, and stay in the feed. */
    public void markFolderAsRead(int folderId) {
        final ArrayList<Long> dialogIds = getChannels(folderId);
        for (int i = 0; i < dialogIds.size(); i++) {
            final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogIds.get(i));
            if (dialog != null && dialog.unread_count > 0 && dialog.top_message > 0) {
                onPostsRead(dialog.id, dialog.top_message, dialog.last_message_date, dialog.unread_count);
            }
        }
    }

    private int getReadMax(long dialogId) {
        Integer value = getMessagesController().dialogs_read_inbox_max.get(dialogId);
        if (value != null && value == Integer.MAX_VALUE) {
            value = null; // "everything", it is not a post's id
        }
        final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        return Math.max(value != null ? value : 0, dialog != null ? dialog.read_inbox_max_id : 0);
    }

    private void reconcile() {
        for (int i = 0; i < channels.size(); i++) {
            reconcile(channels.valueAt(i));
        }
    }

    /** Posts that became read without the feed were read in the channel, here or on another device: they leave the feed. */
    private void reconcile(Channel channel) {
        final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(channel.dialogId);
        if (dialog == null) {
            return;
        }
        final int readMax = getReadMax(channel.dialogId);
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
        channel.known = readMax;
        channel.oldUnread = 0;
        saveChannel(channel);
        getNotificationCenter().postNotificationName(NotificationCenter.feedPostsHidden, channel.dialogId, from, readMax);
    }

    // counters

    public int getUnreadCount(long dialogId) {
        final Channel channel = channels.get(dialogId);
        final TLRPC.Dialog dialog = getMessagesController().dialogs_dict.get(dialogId);
        if (channel == null || dialog == null || ChatObject.isNotInChat(getMessagesController().getChat(-dialogId))) {
            return 0;
        }
        if (dialog.top_message > 0 && dialog.top_message <= getReadBoundary(dialogId)) {
            return 0;
        }
        return Math.max(0, dialog.unread_count - (getReadMax(dialogId) < channel.boundary ? channel.oldUnread : 0));
    }

    public int getFolderUnreadCount(int folderId) {
        int count = 0;
        for (long dialogId : getChannels(folderId)) {
            count += getUnreadCount(dialogId);
        }
        return count;
    }

    public int getUnreadCount() {
        int count = 0;
        for (int i = 0; i < channels.size(); i++) {
            count += getUnreadCount(channels.keyAt(i));
        }
        return count;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (channels.isEmpty()) {
            return;
        }
        if (id == NotificationCenter.updateInterfaces && ((Integer) args[0] & MessagesController.UPDATE_MASK_READ_DIALOG_MESSAGE) == 0) {
            return;
        }
        reconcile();
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }
}
