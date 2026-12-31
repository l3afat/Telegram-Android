package org.telegram.messenger;

import org.telegram.tlgen.*;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLMethod;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * The "Рекомендации" folder of the feed: posts of public channels that Telegram names as similar to the channels of the
 * other folders. The user is not subscribed to them, so nothing here touches the chat list, and all of it (what was seen,
 * what is hidden) lives only on this device. The folder is like a channel: a post is chosen once and stays in it, the new
 * ones are added after it.
 */
public class FeedRecommendations extends BaseController {

    /** The folder's id, far from the ids of the folders made by the user. */
    public static final int FOLDER_ID = 1_000_000;

    private static final String KEY_STATE = "recommendations";

    private static final String KEY_SETTINGS = "recommendations_settings";

    private static final int DAY = 24 * 60 * 60;
    private static final int CHANNELS_PERIOD = 7 * DAY;
    private static final int POSTS_PERIOD = 30 * 60;
    /** Chosen posts stay in the folder for so long. */
    private static final int HISTORY_AGE = 30 * DAY;
    private static final int MAX_HISTORY = 3000;
    /** Views of newer posts are still growing, they say nothing about what is usual for the channel. */
    private static final int FRESH_AGE = DAY / 2;
    /** A channel without recent posts is asked again after this time. */
    private static final int SILENT_PERIOD = DAY;

    private static final int MAX_CHANNELS = 60;
    private static final int MAX_STORED_CHANNELS = 300;
    private static final int MAX_SIMILAR_CHANNELS = 30;
    /** Together with the ones that take the places of silent channels. */
    private static final int MAX_ASKED_CHANNELS = 150;
    private static final int HISTORY_LIMIT = 50;
    private static final int LONG_HISTORY_LIMIT = 100;
    private static final int MIN_USUAL_POSTS = 5;

    public static final int[] PERIODS = {1, 3, 7};
    public static final int MIN_POSTS = 3;
    public static final int MAX_POSTS = 15;

    private static final int MAX_REQUESTS = 6;
    private static final int TIMEOUT = 10_000;
    private static final int RETRY_DELAY = 30_000;
    private static final int FIRST_CHECK_DELAY = 2_000;
    private static final int CHECK_PERIOD = 20_000;
    private static final int SAVE_DELAY = 500;

    private static final int KEEP_UNREAD = 0;
    /** The channels were chosen anew: the unread posts of those that are gone leave the folder. */
    private static final int DROP_OF_REMOVED_CHANNELS = 1;
    /** The user has changed what is chosen: all the unread posts are chosen anew. */
    private static final int DROP_UNREAD = 2;

    /** A post, or an album. */
    private static class Post {
        final long dialogId;
        /** When it was chosen. */
        final int time;
        /** Ascending ids. */
        final ArrayList<TLRPC.Message> messages;
        final String key;
        /** Whether the filters hide it, null while it is not known. */
        Boolean filtered;

        Post(long dialogId, int time, ArrayList<TLRPC.Message> messages) {
            this.dialogId = dialogId;
            this.time = time;
            this.messages = messages;
            key = dialogId + "_" + first().id;
        }

        TLRPC.Message first() {
            return messages.get(0);
        }

        int lastId() {
            return messages.get(messages.size() - 1).id;
        }

        int date() {
            return first().date;
        }
    }

    private final FeedController controller;

    /** Similar channels, the best first. */
    private final ArrayList<Long> channels = new ArrayList<>();
    /** What Telegram has answered about a channel of the user. */
    private static class Similar {
        final int time;
        final ArrayList<Long> channels;

        Similar(int time, ArrayList<Long> channels) {
            this.time = time;
            this.channels = channels;
        }
    }
    private final HashMap<Long, Similar> similar = new HashMap<>();
    /** The channels of the user that {@link #channels} were chosen by. */
    private String rankedSources = "";
    private String askedSources;
    private int askedTime;
    /** Channels without posts in the chosen period: others are in their places. The value is the time of the check. */
    private final HashMap<Long, Integer> silent = new HashMap<>();
    private int postsTime;
    private int drop = KEEP_UNREAD;
    /** In the order in which they were hidden. */
    private final LinkedHashSet<Long> hidden = new LinkedHashSet<>();
    /** {@link Post#key} to the date of the post. */
    private final HashMap<String, Integer> seen = new HashMap<>();

    // what the user has set
    private int period = 3;
    private boolean onlyPopular = true;
    private int postsPerChannel = MIN_POSTS;
    /** The folders whose channels are not used. */
    private final HashSet<Integer> unusedFolders = new HashSet<>();

    /** The posts that can be added, by their channels, the best first. */
    private HashMap<Long, ArrayList<Post>> candidates = new HashMap<>();
    /** What the folder shows: the seen posts, and after them the others by their dates. Null while it is not known. */
    @Nullable
    private ArrayList<Post> shown;
    /** The same by the ids of their messages. */
    private final HashMap<String, Post> shownById = new HashMap<>();
    private final HashMap<Long, Integer> readBoundaries = new HashMap<>();
    private int generation;

    private boolean fileLoaded;
    /** Newer posts have come for the open folder, they are shown the next time it is opened. */
    private boolean updated;
    /** The {@link #candidates} have come after the last choice. */
    private boolean refreshed;
    /** The screens where the folder is open. */
    private final HashSet<Object> viewers = new HashSet<>();
    /** -1: to be counted. */
    private int unreadCount = -1;
    /** The file is being read, or the channels are being asked. */
    private boolean loading;
    private boolean failed;
    private int failures;
    private long lastAttempt;
    /** Telegram has asked to wait: until then nothing is requested. */
    private long blockedUntil;

    FeedRecommendations(FeedController controller, int num) {
        super(num);
        this.controller = controller;
    }

    // storage

    void load() {
        try {
            final String settings = controller.getPreferences().getString(KEY_SETTINGS, null);
            if (settings != null) {
                parseSettings(new JSONObject(settings));
            }
            final String json = controller.getPreferences().getString(KEY_STATE, null);
            if (json == null) {
                return;
            }
            final JSONObject object = new JSONObject(json);
            JSONArray array = object.getJSONArray("hidden");
            for (int i = 0; i < array.length(); i++) {
                hidden.add(array.getLong(i));
            }
            final JSONObject seenObject = object.getJSONObject("seen");
            for (Iterator<String> it = seenObject.keys(); it.hasNext(); ) {
                final String key = it.next();
                seen.put(key, seenObject.getInt(key));
            }
            if (!object.has("similar")) {
                return; // of an older version, all of it is requested anew
            }
            postsTime = object.optInt("postsTime");
            drop = object.optInt("drop");
            rankedSources = object.optString("ranked");
            array = object.getJSONArray("channels");
            for (int i = 0; i < array.length(); i++) {
                channels.add(array.getLong(i));
            }
            final JSONObject silentObject = object.getJSONObject("silent");
            for (Iterator<String> it = silentObject.keys(); it.hasNext(); ) {
                final String key = it.next();
                silent.put(Long.parseLong(key), silentObject.getInt(key));
            }
            array = object.getJSONArray("similar");
            for (int i = 0; i < array.length(); i++) {
                // the channel, the time, the similar ones
                final JSONArray item = array.getJSONArray(i);
                final ArrayList<Long> ids = new ArrayList<>();
                for (int a = 2; a < item.length(); a++) {
                    ids.add(item.getLong(a));
                }
                similar.put(item.getLong(0), new Similar(item.getInt(1), ids));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private final Runnable saveRunnable = this::save;

    /** While the user reads, not after every post. */
    private void saveLater() {
        AndroidUtilities.cancelRunOnUIThread(saveRunnable);
        AndroidUtilities.runOnUIThread(saveRunnable, SAVE_DELAY);
    }

    private void save() {
        AndroidUtilities.cancelRunOnUIThread(saveRunnable);
        try {
            final JSONObject object = new JSONObject();
            object.put("postsTime", postsTime);
            object.put("drop", drop);
            object.put("ranked", rankedSources);
            object.put("channels", new JSONArray(channels));
            object.put("hidden", new JSONArray(hidden));
            final JSONObject seenObject = new JSONObject();
            for (Map.Entry<String, Integer> entry : seen.entrySet()) {
                seenObject.put(entry.getKey(), entry.getValue());
            }
            object.put("seen", seenObject);
            final JSONObject silentObject = new JSONObject();
            for (Map.Entry<Long, Integer> entry : silent.entrySet()) {
                silentObject.put(Long.toString(entry.getKey()), entry.getValue());
            }
            object.put("silent", silentObject);
            final JSONArray similarArray = new JSONArray();
            for (Map.Entry<Long, Similar> entry : similar.entrySet()) {
                final JSONArray item = new JSONArray();
                item.put(entry.getKey().longValue());
                item.put(entry.getValue().time);
                for (long dialogId : entry.getValue().channels) {
                    item.put(dialogId);
                }
                similarArray.put(item);
            }
            object.put("similar", similarArray);
            controller.getPreferences().edit().putString(KEY_STATE, object.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private File getFile() {
        return new File(ApplicationLoader.getFilesDirFixed(), "feed_recommendations_history_" + currentAccount);
    }

    /** Of the versions that did not keep the history. */
    private File getOldFile() {
        return new File(ApplicationLoader.getFilesDirFixed(), "feed_recommendations_" + currentAccount);
    }

    /** The posts are in a file of their own: Telegram's storage of messages does not know about pieces of channels it does not follow. */
    private void saveFile() {
        final ArrayList<Post> posts = new ArrayList<>(shown);
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final SerializedData data = new SerializedData();
            try {
                data.writeInt32(posts.size());
                for (int i = 0; i < posts.size(); i++) {
                    final Post post = posts.get(i);
                    data.writeInt64(post.dialogId);
                    data.writeInt32(post.time);
                    data.writeInt32(post.messages.size());
                    for (int a = 0; a < post.messages.size(); a++) {
                        final SerializedData messageData = new SerializedData();
                        post.messages.get(a).serializeToStream(messageData);
                        data.writeByteArray(messageData.toByteArray());
                        messageData.cleanup();
                    }
                }
                final File temp = new File(getFile().getPath() + "_temp");
                try (FileOutputStream stream = new FileOutputStream(temp)) {
                    stream.write(data.toByteArray());
                }
                if (!temp.renameTo(getFile())) {
                    temp.delete();
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                data.cleanup();
            }
        });
    }

    private void loadFile() {
        final HashSet<Long> chatIds = new HashSet<>();
        for (long dialogId : channels) {
            chatIds.add(-dialogId);
        }
        for (long dialogId : controller.getPinnedChannels(FOLDER_ID)) {
            chatIds.add(-dialogId);
        }
        final int loadSession = session;
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final ArrayList<Post> loaded = new ArrayList<>();
            getOldFile().delete();
            final File file = getFile();
            if (file.exists()) {
                SerializedData data = null;
                try {
                    data = new SerializedData(file);
                    final int count = data.readInt32(true);
                    for (int i = 0; i < count; i++) {
                        final long dialogId = data.readInt64(true);
                        final int time = data.readInt32(true);
                        final int size = data.readInt32(true);
                        final ArrayList<TLRPC.Message> messages = new ArrayList<>();
                        for (int a = 0; a < size; a++) {
                            final SerializedData messageData = new SerializedData(data.readByteArray(true));
                            final TLRPC.Message message = TLRPC.Message.TLdeserialize(messageData, messageData.readInt32(true), false);
                            messageData.cleanup();
                            if (message != null) {
                                message.dialog_id = dialogId;
                                messages.add(message);
                            }
                        }
                        if (!messages.isEmpty()) {
                            loaded.add(new Post(dialogId, time, messages));
                        }
                    }
                } catch (Exception e) {
                    FileLog.e(e); // with what was read
                } finally {
                    if (data != null) {
                        data.cleanup();
                    }
                }
            }
            final ArrayList<TLGen_User> users = new ArrayList<>();
            final ArrayList<TLGen_Chat> chats = new ArrayList<>();
            try {
                final ArrayList<Long> usersToLoad = new ArrayList<>();
                for (int i = 0; i < loaded.size(); i++) {
                    chatIds.add(-loaded.get(i).dialogId);
                }
                final ArrayList<Long> chatsToLoad = new ArrayList<>(chatIds);
                for (int i = 0; i < loaded.size(); i++) {
                    final Post post = loaded.get(i);
                    for (int a = 0; a < post.messages.size(); a++) {
                        MessagesStorage.addUsersAndChatsFromMessage(post.messages.get(a), usersToLoad, chatsToLoad, null);
                    }
                }
                if (!usersToLoad.isEmpty()) {
                    getMessagesStorage().getUsersInternal(usersToLoad, users);
                }
                if (!chatsToLoad.isEmpty()) {
                    getMessagesStorage().getChatsInternal(TextUtils.join(",", chatsToLoad), chats);
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (loadSession != session) {
                    return;
                }
                getMessagesController().putUsers(users, true);
                getMessagesController().putChats(chats, true);
                fileLoaded = true;
                if (loaded.isEmpty() || getActiveChannels().isEmpty()) {
                    postsTime = 0;
                }
                loading = false;
                final boolean stale = isStale();
                if (!loaded.isEmpty() || !stale) {
                    setShown(loaded);
                    select();
                } // otherwise there is nothing from the last time, it is being loaded
                if (stale) {
                    startRefresh();
                }
                if (shown != null) {
                    getNotificationCenter().postNotificationName(NotificationCenter.feedRecommendationsUpdated);
                    getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
                }
            });
        });
    }

    /** Logout. */
    void clear() {
        stopRequests();
        AndroidUtilities.cancelRunOnUIThread(saveRunnable);
        channels.clear();
        similar.clear();
        silent.clear();
        rankedSources = "";
        askedSources = null;
        postsTime = 0;
        drop = KEEP_UNREAD;
        hidden.clear();
        seen.clear();
        period = 3;
        onlyPopular = true;
        postsPerChannel = MIN_POSTS;
        unusedFolders.clear();
        candidates = new HashMap<>();
        shown = null;
        shownById.clear();
        readBoundaries.clear();
        updated = false;
        refreshed = false;
        unreadCount = -1;
        fileLoaded = false;
        loading = false;
        failed = false;
        failures = 0;
        lastAttempt = 0;
        blockedUntil = 0;
        generation++;
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            getFile().delete();
            getOldFile().delete();
        });
    }

    // settings

    private void parseSettings(JSONObject object) throws Exception {
        period = object.getInt("period");
        onlyPopular = object.getBoolean("popular");
        postsPerChannel = Math.max(MIN_POSTS, Math.min(MAX_POSTS, object.getInt("posts")));
        final JSONArray array = object.getJSONArray("unused");
        unusedFolders.clear();
        for (int i = 0; i < array.length(); i++) {
            unusedFolders.add(array.getInt(i));
        }
    }

    JSONObject exportSettings() throws Exception {
        final JSONObject object = new JSONObject();
        object.put("period", period);
        object.put("popular", onlyPopular);
        object.put("posts", postsPerChannel);
        final ArrayList<Integer> unused = new ArrayList<>(unusedFolders);
        Collections.sort(unused);
        object.put("unused", new JSONArray(unused));
        return object;
    }

    /** From a copy of the themes. */
    void importSettings(JSONObject object) throws Exception {
        parseSettings(object);
        onSettingsChanged();
    }

    private void saveSettings() {
        try {
            controller.getPreferences().edit().putString(KEY_SETTINGS, exportSettings().toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void onSettingsChanged() {
        saveSettings();
        silent.clear(); // the period may be another one
        candidates = new HashMap<>();
        drop = DROP_UNREAD;
        updated = false;
        refreshed = false;
        refreshNow();
    }

    /** Without waiting for the time of the next refresh. What is being requested now is of no use anymore. */
    private void refreshNow() {
        if (loading && fileLoaded) {
            stopRequests();
            loading = false;
        }
        postsTime = 0;
        lastAttempt = 0;
        failures = 0;
        save();
        startChecking();
    }

    /** The posts of these last days are chosen. */
    public int getPeriod() {
        return period;
    }

    public void setPeriod(int days) {
        if (period != days) {
            period = days;
            onSettingsChanged();
        }
    }

    /** Only the posts that got more views than usual for their channel. */
    public boolean isOnlyPopular() {
        return onlyPopular;
    }

    public void setOnlyPopular(boolean only) {
        if (onlyPopular != only) {
            onlyPopular = only;
            onSettingsChanged();
        }
    }

    /** For the {@link #getPeriod}. */
    public int getPostsPerChannel() {
        return postsPerChannel;
    }

    public void setPostsPerChannel(int count) {
        if (postsPerChannel != count) {
            postsPerChannel = count;
            onSettingsChanged();
        }
    }

    /** The channels are looked for by the ones of this folder. */
    public boolean isFolderUsed(int folderId) {
        return !unusedFolders.contains(folderId);
    }

    /** @return false if it is the last one: it stays */
    public boolean setFolderUsed(int folderId, boolean used) {
        if (used) {
            unusedFolders.remove(folderId);
        } else {
            boolean last = true;
            for (MessagesController.DialogFilter folder : controller.getOwnFolders()) {
                last &= folder.id == folderId || !isFolderUsed(folder.id);
            }
            if (last) {
                return false;
            }
            unusedFolders.add(folderId);
        }
        saveSettings();
        lastAttempt = 0;
        startChecking();
        return true;
    }

    void onFolderRemoved(int folderId) {
        unusedFolders.remove(folderId);
        boolean used = false;
        for (MessagesController.DialogFilter folder : controller.getOwnFolders()) {
            used |= isFolderUsed(folder.id);
        }
        if (!used) {
            unusedFolders.clear();
        }
        saveSettings();
    }

    // state

    /** Changes whenever the folder is to be shown anew. */
    public int getGeneration() {
        return generation;
    }

    public boolean isReady() {
        return shown != null;
    }

    /** The last refresh brought nothing: there is no connection. */
    public boolean isFailed() {
        return failed;
    }

    /** There is nothing to look for similar channels to. */
    public boolean hasSourceChannels() {
        return !getSourceChannels().isEmpty();
    }

    /**
     * The user opens the folder. It shows at once what is on the device; what is out of date is requested in the background.
     * {@link #getGeneration} changes if the folder shows something else now.
     */
    public void open(Object viewer) {
        viewers.add(viewer);
        if (!fileLoaded) {
            if (!loading) {
                loading = true;
                loadFile();
            }
            return;
        }
        final boolean refresh = !loading && isStale();
        if (shown != null && viewers.size() == 1 && updated) {
            select();
        }
        if (refresh) {
            startRefresh();
        } else if (shown == null && !loading) {
            select();
        }
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    /** The user has left the folder. */
    public void close(Object viewer) {
        if (viewers.remove(viewer) && viewers.isEmpty() && updated) {
            AndroidUtilities.runOnUIThread(() -> {
                if (viewers.isEmpty() && updated) {
                    show();
                }
            });
        }
    }

    /** The connection is back. */
    public void retry() {
        if (failed && !loading) {
            lastAttempt = 0;
            startRefresh();
        }
    }

    // while the app is open the posts are kept up to date, also for the hidden folder

    private final Runnable checkRunnable = this::check;

    void startChecking() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
        AndroidUtilities.runOnUIThread(checkRunnable, FIRST_CHECK_DELAY);
    }

    void stopChecking() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
    }

    private void check() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
        AndroidUtilities.runOnUIThread(checkRunnable, CHECK_PERIOD);
        if (loading || UserConfig.selectedAccount != currentAccount || !getUserConfig().isClientActivated() || !getMessagesController().dialogsLoaded ||
                getConnectionsManager().getConnectionState() != ConnectionsManager.ConnectionStateConnected || !hasSourceChannels()) {
            return;
        }
        if (!fileLoaded) {
            loading = true;
            loadFile();
        } else if (isStale((long) RETRY_DELAY << Math.min(failures, 6))) { // less and less often while it fails
            startRefresh();
        }
    }

    private void startRefresh() {
        loading = true;
        if (shown != null && shown.isEmpty() && !viewers.isEmpty()) {
            shown = null; // the user waits for the first posts
            generation++;
        }
        AndroidUtilities.runOnUIThread(this::refresh);
    }

    /** What was requested is here, or has failed. */
    private void onRefreshed() {
        if (!loading) {
            return; // the account has left meanwhile
        }
        loading = false;
        failures = failed ? failures + 1 : 0;
        if (shown != null && !shown.isEmpty()) {
            if (failed) {
                return;
            }
            if (!viewers.isEmpty() && drop != DROP_UNREAD) { // the user waits for what they have set
                updated = true;
                return;
            }
        }
        show();
    }

    private boolean isStale() {
        return isStale(RETRY_DELAY);
    }

    private boolean isStale(long retryDelay) {
        if (lastAttempt != 0 && Math.abs(System.currentTimeMillis() - lastAttempt) < retryDelay) {
            return false;
        }
        if (System.currentTimeMillis() < blockedUntil) {
            return false;
        }
        return Math.abs(getConnectionsManager().getCurrentTime() - postsTime) >= POSTS_PERIOD || !rankedSources.equals(getSourcesKey()) || needSimilar();
    }

    private boolean canRecommend(long dialogId) {
        final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
        return ChatObject.isChannelAndNotMegaGroup(chat) && ChatObject.isNotInChat(chat) && !ChatObject.isKickedFromChat(chat) && !hidden.contains(dialogId);
    }

    private boolean isSilent(long dialogId) {
        final Integer time = silent.get(dialogId);
        return time != null && Math.abs(getConnectionsManager().getCurrentTime() - time) < SILENT_PERIOD;
    }

    /** The channels in use, the best first. */
    private ArrayList<Long> getActiveChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        for (int i = 0; i < channels.size() && result.size() < MAX_CHANNELS; i++) {
            if (canRecommend(channels.get(i)) && !isSilent(channels.get(i))) {
                result.add(channels.get(i));
            }
        }
        return result;
    }

    public int getChannelsCount() {
        return getActiveChannels().size();
    }

    /** All the channels of the folders in use, also those that are not loaded yet. */
    private LinkedHashSet<Long> getAllSourceChannels() {
        final LinkedHashSet<Long> result = new LinkedHashSet<>();
        for (MessagesController.DialogFilter folder : controller.getOwnFolders()) {
            if (isFolderUsed(folder.id)) {
                result.addAll(folder.alwaysShow);
            }
        }
        return result;
    }

    private String getSourcesKey() {
        final ArrayList<Long> ids = new ArrayList<>(getAllSourceChannels());
        Collections.sort(ids);
        return Utilities.MD5(TextUtils.join(",", ids));
    }

    /** The ones that can be asked about. */
    private ArrayList<Long> getSourceChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        for (long dialogId : getAllSourceChannels()) {
            if (controller.canAdd(dialogId)) {
                result.add(dialogId);
            }
        }
        return result;
    }

    /** Channels of the user that Telegram was not asked about yet, or a long time ago. */
    private ArrayList<Long> getSourcesToAsk() {
        final int now = getConnectionsManager().getCurrentTime();
        final ArrayList<Long> result = new ArrayList<>();
        for (long dialogId : getSourceChannels()) {
            final Similar found = similar.get(dialogId);
            if (found == null || Math.abs(now - found.time) >= CHANNELS_PERIOD) {
                result.add(dialogId);
            }
        }
        return result;
    }

    /** Those that did not answer are asked again together with the next refresh of the posts. */
    private boolean needSimilar() {
        return (!getSourcesKey().equals(askedSources) || Math.abs(getConnectionsManager().getCurrentTime() - askedTime) >= POSTS_PERIOD) && !getSourcesToAsk().isEmpty();
    }

    // requests

    private interface OnResponse {
        /** @param response null if it has failed */
        void run(@Nullable TLObject response);
    }

    private final ArrayDeque<Runnable> queue = new ArrayDeque<>();
    private final ArrayList<Integer> requestIds = new ArrayList<>();
    private int session;
    private int running;
    private Runnable onQueueEnd;
    private final Runnable timeoutRunnable = this::onTimeout;

    private void startQueue(Runnable onEnd) {
        onQueueEnd = onEnd;
        running = 0;
        requestIds.clear();
        restartTimeout();
        runQueue();
    }

    private void restartTimeout() {
        AndroidUtilities.cancelRunOnUIThread(timeoutRunnable);
        AndroidUtilities.runOnUIThread(timeoutRunnable, TIMEOUT);
    }

    private void ask(Runnable request) {
        if (System.currentTimeMillis() >= blockedUntil) {
            queue.add(request);
        }
    }

    private void runQueue() {
        while (running < MAX_REQUESTS && !queue.isEmpty()) {
            running++;
            queue.poll().run();
        }
        if (running == 0 && onQueueEnd != null) {
            final Runnable end = onQueueEnd;
            stopRequests();
            end.run();
        }
    }

    private void send(TLMethod<?> request, OnResponse onResponse) {
        final int requestSession = session;
        final int[] requestId = new int[1];
        requestId[0] = getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (requestSession != session) {
                return;
            }
            requestIds.remove((Integer) requestId[0]);
            running--;
            restartTimeout();
            if (error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                queue.clear();
                blockedUntil = System.currentTimeMillis() + Math.max(1, Utilities.parseInt(error.text)) * 1000L;
            }
            onResponse.run(error == null ? response : null);
            runQueue();
        }), ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        requestIds.add(requestId[0]);
    }

    /** Goes on with what has come. */
    private void onTimeout() {
        final Runnable end = onQueueEnd;
        stopRequests();
        if (end != null) {
            end.run();
        }
    }

    private void stopRequests() {
        session++;
        AndroidUtilities.cancelRunOnUIThread(timeoutRunnable);
        queue.clear();
        for (int i = 0; i < requestIds.size(); i++) {
            getConnectionsManager().cancelRequest(requestIds.get(i), true);
        }
        requestIds.clear();
        running = 0;
        onQueueEnd = null;
    }

    private void refresh() {
        if (!loading) {
            return; // the account has left meanwhile
        }
        failed = false;
        lastAttempt = System.currentTimeMillis();
        if (needSimilar()) {
            requestSimilar();
        } else {
            rank();
            requestPosts();
        }
    }

    private void requestSimilar() {
        askedSources = getSourcesKey();
        askedTime = getConnectionsManager().getCurrentTime();
        final int[] answers = new int[1];
        for (long source : getSourcesToAsk()) {
            ask(() -> {
                final TLMethod_channels_getChannelRecommendations req = new TLMethod_channels_getChannelRecommendations();
                req.channel = getMessagesController().getInputChannel(-source);
                send(req, response -> {
                    if (!(response instanceof TLGen_messages_Chats)) {
                        return;
                    }
                    answers[0]++;
                    final ArrayList<TLGen_Chat> chats = ((TLGen_messages_Chats) response).chats;
                    getMessagesStorage().putUsersAndChats(null, chats, true, true);
                    getMessagesController().putChats(chats, false);
                    final ArrayList<Long> ids = new ArrayList<>();
                    for (int i = 0; i < chats.size() && ids.size() < MAX_SIMILAR_CHANNELS; i++) {
                        if (ChatObject.isChannelAndNotMegaGroup(chats.get(i))) {
                            ids.add(-chats.get(i).id);
                        }
                    }
                    similar.put(source, new Similar(getConnectionsManager().getCurrentTime(), ids));
                });
            });
        }
        startQueue(() -> {
            if (answers[0] == 0 && similar.isEmpty()) {
                failed = true;
                onRefreshed();
                return;
            }
            rank();
            requestPosts();
        });
    }

    /** The channels that are similar to several of the user's come first. */
    private void rank() {
        final LinkedHashSet<Long> sources = getAllSourceChannels();
        similar.keySet().retainAll(sources);
        final HashMap<Long, Float> scores = new HashMap<>();
        for (Similar found : similar.values()) {
            final int count = found.channels.size();
            for (int i = 0; i < count; i++) {
                final long dialogId = found.channels.get(i);
                final Float score = scores.get(dialogId);
                // the place in the list decides only between channels that are similar to the same number of the user's
                scores.put(dialogId, (score != null ? score : 0) + 1f + 0.01f * (count - i) / count);
            }
        }
        final ArrayList<Long> found = new ArrayList<>();
        for (long dialogId : scores.keySet()) {
            // hidden and joined ones are left out later: the user may change their mind
            if (!sources.contains(dialogId)) {
                found.add(dialogId);
            }
        }
        Collections.sort(found, (a, b) -> {
            final int order = Float.compare(scores.get(b), scores.get(a));
            return order != 0 ? order : Long.compare(b, a);
        });
        channels.clear();
        channels.addAll(found.subList(0, Math.min(found.size(), MAX_STORED_CHANNELS)));
        final String key = getSourcesKey();
        if (!key.equals(rankedSources)) {
            rankedSources = key;
            drop = Math.max(drop, DROP_OF_REMOVED_CHANNELS);
        }
        save();
    }

    /** A channel without posts in the chosen period gives its place to the next one. */
    private void requestPosts() {
        final ArrayDeque<Long> next = new ArrayDeque<>();
        for (long dialogId : channels) {
            if (canRecommend(dialogId) && !isSilent(dialogId)) {
                next.add(dialogId);
            }
        }
        final HashMap<Long, ArrayList<Post>> received = new HashMap<>();
        final int[] asked = new int[1];
        for (int i = 0; i < MAX_CHANNELS; i++) {
            requestNextPosts(next, asked, received);
        }
        startQueue(() -> {
            if (asked[0] > 0 && received.isEmpty()) {
                failed = true;
            } else {
                candidates = received;
                refreshed = true;
                postsTime = getConnectionsManager().getCurrentTime();
            }
            onRefreshed();
        });
    }

    private void requestNextPosts(ArrayDeque<Long> next, int[] asked, HashMap<Long, ArrayList<Post>> received) {
        if (next.isEmpty() || asked[0] >= MAX_ASKED_CHANNELS) {
            return;
        }
        asked[0]++;
        final long dialogId = next.poll();
        ask(() -> {
            final int limit = period > 3 ? LONG_HISTORY_LIMIT : HISTORY_LIMIT;
            final TLMethod_messages_getHistory req = new TLMethod_messages_getHistory();
            req.peer = getMessagesController().getInputPeer(dialogId);
            req.limit = limit;
            send(req, response -> {
                if (!(response instanceof TLGen_messages_Messages)) {
                    return;
                }
                final TLGen_messages_Messages history = (TLGen_messages_Messages) response;
                getMessagesStorage().putUsersAndChats(history.users, history.chats, true, true);
                getMessagesController().putUsers(history.users, false);
                getMessagesController().putChats(history.chats, false);
                final int now = getConnectionsManager().getCurrentTime();
                final ArrayList<Post> posts = getPosts(dialogId, history.messages, limit, now);
                received.put(dialogId, choosePosts(posts, now));
                if (posts.isEmpty() || now - posts.get(posts.size() - 1).date() >= period * DAY) {
                    silent.put(dialogId, now);
                    requestNextPosts(next, asked, received);
                } else {
                    silent.remove(dialogId);
                }
            });
        });
    }

    /** The oldest first. */
    private static ArrayList<Post> getPosts(long dialogId, ArrayList<TLRPC.Message> history, int limit, int now) {
        final ArrayList<TLRPC.Message> messages = new ArrayList<>(history);
        Collections.sort(messages, (a, b) -> Integer.compare(a.id, b.id));
        final ArrayList<ArrayList<TLRPC.Message>> posts = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            final TLRPC.Message message = messages.get(i);
            // a repost has the views of the original post
            if (message instanceof TLRPC.TL_messageService || message instanceof TLRPC.TL_messageEmpty || message.fwd_from != null && message.fwd_from.channel_post != 0 && MessageObject.getPeerId(message.fwd_from.from_id) != dialogId) {
                continue;
            }
            message.dialog_id = dialogId;
            final ArrayList<TLRPC.Message> last = posts.isEmpty() ? null : posts.get(posts.size() - 1);
            if (message.grouped_id != 0 && last != null && last.get(0).grouped_id == message.grouped_id) {
                last.add(message);
            } else {
                final ArrayList<TLRPC.Message> post = new ArrayList<>();
                post.add(message);
                posts.add(post);
            }
        }
        if (!posts.isEmpty() && posts.get(0).get(0).grouped_id != 0 && messages.size() >= limit) {
            posts.remove(0); // the beginning of this album may be missing
        }
        final ArrayList<Post> result = new ArrayList<>();
        for (int i = 0; i < posts.size(); i++) {
            result.add(new Post(dialogId, now, posts.get(i)));
        }
        return result;
    }

    /** The posts of the chosen period: the ones that got more views than usual for this channel, or all of them. The best (the newest) first. */
    private ArrayList<Post> choosePosts(ArrayList<Post> posts, int now) {
        final ArrayList<Integer> usual = new ArrayList<>();
        final ArrayList<Integer> all = new ArrayList<>();
        for (int i = 0; i < posts.size(); i++) {
            final int views = getViews(posts.get(i).messages);
            all.add(views);
            if (now - posts.get(i).date() >= FRESH_AGE) {
                usual.add(views);
            }
        }
        final ArrayList<Post> result = new ArrayList<>();
        if (all.isEmpty()) {
            return result;
        }
        final int median = getMedian(usual.size() >= MIN_USUAL_POSTS ? usual : all);
        for (int i = posts.size() - 1; i >= 0; i--) {
            if (now - posts.get(i).date() < period * DAY && (!onlyPopular || getViews(posts.get(i).messages) > median)) {
                result.add(posts.get(i));
            }
        }
        if (onlyPopular) {
            Collections.sort(result, (a, b) -> Integer.compare(getViews(b.messages), getViews(a.messages)));
        }
        return result;
    }

    private static int getViews(ArrayList<TLRPC.Message> post) {
        int views = 0;
        for (int i = 0; i < post.size(); i++) {
            views = Math.max(views, post.get(i).views);
        }
        return views;
    }

    private static int getMedian(ArrayList<Integer> values) {
        Collections.sort(values);
        return values.get(values.size() / 2);
    }

    // what is shown

    private void show() {
        select();
        getNotificationCenter().postNotificationName(NotificationCenter.feedRecommendationsUpdated);
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    private void setShown(ArrayList<Post> posts) {
        shown = posts;
        shownById.clear();
        for (int i = 0; i < posts.size(); i++) {
            final Post post = posts.get(i);
            for (int a = 0; a < post.messages.size(); a++) {
                shownById.put(post.dialogId + "_" + post.messages.get(a).id, post);
            }
        }
        readBoundaries.clear();
        unreadCount = -1;
        generation++;
    }

    /** Adds the new posts after the seen ones, and removes what is too old. */
    private void select() {
        final int now = getConnectionsManager().getCurrentTime();
        final HashSet<String> pinned = new HashSet<>();
        for (FeedController.Pin pin : controller.getPins(FOLDER_ID)) {
            pinned.add(pin.dialogId + "_" + pin.messageId);
        }
        final ArrayList<Post> kept = new ArrayList<>();
        for (int i = 0; shown != null && i < shown.size(); i++) {
            final Post post = shown.get(i);
            if (!isPinned(post, pinned) && (now - post.time > HISTORY_AGE ||
                    !isSeen(post) && refreshed && (drop == DROP_UNREAD || drop == DROP_OF_REMOVED_CHANNELS && !channels.contains(post.dialogId)))) {
                continue;
            }
            kept.add(post);
        }
        final HashSet<String> keptKeys = new HashSet<>();
        final HashMap<Long, Integer> counts = new HashMap<>();
        // a channel is read up to a post, as any chat: older posts can't come after it
        final HashMap<Long, Integer> seenIds = new HashMap<>();
        for (Post post : kept) {
            keptKeys.add(post.key);
            if (now - post.date() < period * DAY) {
                final Integer count = counts.get(post.dialogId);
                counts.put(post.dialogId, count == null ? 1 : count + 1);
            }
            if (isSeen(post)) {
                putMax(seenIds, post.dialogId, post.lastId());
            }
        }
        for (Iterator<Map.Entry<String, Integer>> it = seen.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, Integer> entry = it.next();
            if (!keptKeys.contains(entry.getKey()) && now - entry.getValue() > HISTORY_AGE) {
                it.remove();
                continue;
            }
            final int separator = entry.getKey().indexOf('_');
            putMax(seenIds, Long.parseLong(entry.getKey().substring(0, separator)), Integer.parseInt(entry.getKey().substring(separator + 1)));
        }
        final ArrayList<Post> added = new ArrayList<>();
        for (Map.Entry<Long, ArrayList<Post>> entry : candidates.entrySet()) {
            final long dialogId = entry.getKey();
            if (!canRecommend(dialogId)) {
                continue;
            }
            final Integer seenId = seenIds.get(dialogId);
            final Integer keptCount = counts.get(dialogId);
            int count = keptCount != null ? keptCount : 0;
            for (Post post : entry.getValue()) {
                if (count >= postsPerChannel) {
                    break;
                }
                if (now - post.date() >= period * DAY || seenId != null && post.first().id <= seenId || keptKeys.contains(post.key) || isFiltered(post)) {
                    continue;
                }
                count++;
                added.add(post);
            }
        }
        candidates = new HashMap<>();
        updated = false;
        if (refreshed) {
            refreshed = false;
            drop = KEEP_UNREAD;
        }
        final boolean changed = shown == null || !added.isEmpty() || kept.size() != shown.size();
        if (changed) {
            ArrayList<Post> posts = kept;
            if (!added.isEmpty()) {
                posts = new ArrayList<>();
                final ArrayList<Post> unread = new ArrayList<>(added);
                for (Post post : kept) {
                    (isSeen(post) ? posts : unread).add(post);
                }
                Collections.sort(unread, (a, b) -> FeedController.comparePosts(a.date(), a.dialogId, a.first().id, b.date(), b.dialogId, b.first().id));
                posts.addAll(unread);
                for (Iterator<Post> it = posts.iterator(); posts.size() > MAX_HISTORY && it.hasNext(); ) {
                    if (!isPinned(it.next(), pinned)) {
                        it.remove();
                    }
                }
                controller.setPosition(FOLDER_ID, null); // it opens at the first unread post
            }
            setShown(posts);
            saveFile();
        }
        save();
    }

    private static void putMax(HashMap<Long, Integer> ids, long dialogId, int id) {
        final Integer was = ids.get(dialogId);
        if (was == null || was < id) {
            ids.put(dialogId, id);
        }
    }

    private static boolean isPinned(Post post, HashSet<String> pinned) {
        for (int i = 0; i < post.messages.size() && !pinned.isEmpty(); i++) {
            if (pinned.contains(post.dialogId + "_" + post.messages.get(i).id)) {
                return true;
            }
        }
        return false;
    }

    /** Hidden posts do not take the places of others. */
    private boolean isFiltered(Post post) {
        if (post.filtered == null) {
            post.filtered = checkFiltered(post);
        }
        return post.filtered;
    }

    private boolean checkFiltered(Post post) {
        if (!controller.getFilters().isActive(FOLDER_ID)) {
            return false;
        }
        final ArrayList<MessageObject> messages = new ArrayList<>();
        for (int i = 0; i < post.messages.size(); i++) {
            messages.add(new MessageObject(currentAccount, post.messages.get(i), false, false));
            controller.getFilters().isHidden(FOLDER_ID, messages.get(i)); // the text of an album is on one of its photos
        }
        for (int i = 0; i < messages.size(); i++) {
            if (!controller.getFilters().isHidden(FOLDER_ID, messages.get(i))) {
                return false;
            }
        }
        return true;
    }

    ArrayList<Long> getChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        if (shown == null) {
            return result;
        }
        final LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (int i = 0; i < shown.size(); i++) {
            if (!hidden.contains(shown.get(i).dialogId)) {
                ids.add(shown.get(i).dialogId);
            }
        }
        ids.addAll(controller.getPinnedChannels(FOLDER_ID));
        for (long dialogId : ids) {
            if (getMessagesController().getChat(-dialogId) != null) {
                result.add(dialogId);
            }
        }
        return result;
    }

    boolean isPostVisible(long dialogId, int messageId) {
        return !hidden.contains(dialogId) && shownById.containsKey(dialogId + "_" + messageId);
    }

    private boolean isSeen(Post post) {
        return seen.containsKey(post.key);
    }

    /** The messages of the folder, the last ones first. */
    public ArrayList<TLRPC.Message> getMessages() {
        final ArrayList<TLRPC.Message> result = new ArrayList<>();
        for (int i = 0; shown != null && i < shown.size(); i++) {
            final Post post = shown.get(i);
            if (hidden.contains(post.dialogId)) {
                continue;
            }
            for (int a = 0; a < post.messages.size(); a++) {
                final TLRPC.Message message = post.messages.get(a);
                message.unread = !isSeen(post);
                result.add(message);
            }
        }
        Collections.reverse(result);
        return result;
    }

    /** The posts of a channel are seen in the order of their ids, as in any chat. */
    int getReadBoundary(long dialogId) {
        if (readBoundaries.isEmpty()) {
            readBoundaries.put(0L, 0); // counted
            for (int i = 0; shown != null && i < shown.size(); i++) {
                if (isSeen(shown.get(i))) {
                    putMax(readBoundaries, shown.get(i).dialogId, shown.get(i).lastId());
                }
            }
        }
        final Integer boundary = readBoundaries.get(dialogId);
        return boundary != null ? boundary : 0;
    }

    void onPostsRead(long dialogId, int maxId) {
        boolean changed = false;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            final Post post = shown.get(i);
            if (post.dialogId == dialogId && post.first().id <= maxId) {
                changed |= seen.put(post.key, post.date()) == null;
            }
        }
        if (changed) {
            saveLater();
            onUnreadChanged();
        }
    }

    /** All of them: the user is at the end, or has asked for it. */
    void markAsRead() {
        boolean changed = false;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            changed |= !hidden.contains(shown.get(i).dialogId) && seen.put(shown.get(i).key, shown.get(i).date()) == null;
        }
        if (changed) {
            save();
            onUnreadChanged();
        }
    }

    private void onUnreadChanged() {
        unreadCount = -1;
        readBoundaries.clear();
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    void onFiltersChanged() {
        unreadCount = -1;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            shown.get(i).filtered = null;
        }
        for (ArrayList<Post> posts : candidates.values()) {
            for (Post post : posts) {
                post.filtered = null;
            }
        }
    }

    /** Photos of an album count one by one, as in any chat. */
    int getUnreadCount() {
        if (unreadCount < 0) {
            unreadCount = 0;
            for (int i = 0; shown != null && i < shown.size(); i++) {
                final Post post = shown.get(i);
                if (!hidden.contains(post.dialogId) && !isSeen(post) && !isFiltered(post)) {
                    unreadCount += post.messages.size();
                }
            }
        }
        return unreadCount;
    }

    // hidden channels

    boolean isHidden(long dialogId) {
        return hidden.contains(dialogId);
    }

    public ArrayList<Long> getHidden() {
        return new ArrayList<>(hidden);
    }

    /** From a copy of the themes. */
    void setHidden(ArrayList<Long> dialogIds) {
        hidden.clear();
        hidden.addAll(dialogIds);
        save();
        onUnreadChanged();
        generation++;
        getNotificationCenter().postNotificationName(NotificationCenter.feedRecommendationsUpdated);
    }

    /** @return the pins that are gone together with the channel, for {@link #showChannel} */
    public ArrayList<FeedController.Pin> hideChannel(long dialogId) {
        hidden.add(dialogId);
        save();
        onUnreadChanged();
        return controller.unpinChannel(FOLDER_ID, dialogId);
    }

    public void showChannel(long dialogId, ArrayList<FeedController.Pin> pins) {
        hidden.remove(dialogId);
        save();
        onUnreadChanged();
        if (!pins.isEmpty()) {
            controller.restorePins(FOLDER_ID, pins);
        }
        generation++;
        getNotificationCenter().postNotificationName(NotificationCenter.feedRecommendationsUpdated);
    }

    // search, only in the posts of the folder

    public ArrayList<TLRPC.Message> search(String query) {
        final ArrayList<TLRPC.Message> result = new ArrayList<>();
        final String[] words = FeedFilters.normalizeText(query).trim().split("\\s+");
        for (TLRPC.Message message : getMessages()) {
            final String text = message.message != null ? FeedFilters.normalizeText(message.message) : "";
            boolean found = true;
            for (String word : words) {
                found &= text.contains(word);
            }
            if (found) {
                result.add(message);
            }
        }
        return result;
    }
}
