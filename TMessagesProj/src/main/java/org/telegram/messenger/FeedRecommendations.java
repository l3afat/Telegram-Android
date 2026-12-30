package org.telegram.messenger;

import android.text.TextUtils;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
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
import java.util.Map;

/**
 * The "Рекомендации" folder of the feed: posts of public channels that Telegram names as similar to the channels of the
 * other folders. The user is not subscribed to them, so nothing here touches the chat list, and all of it (what was seen,
 * what is hidden) lives only on this device. Everything is requested only when the folder is being opened.
 */
public class FeedRecommendations extends BaseController {

    /** The folder's id, far from the ids of the folders made by the user. */
    public static final int FOLDER_ID = 1_000_000;

    private static final String KEY_STATE = "recommendations";

    private static final int DAY = 24 * 60 * 60;
    private static final int CHANNELS_PERIOD = 7 * DAY;
    private static final int POSTS_PERIOD = 30 * 60;
    /** The posts of these last days are shown. */
    private static final int POSTS_AGE = 3 * DAY;
    private static final int SEEN_PERIOD = POSTS_AGE + DAY;
    /** Views of newer posts are still growing, they say nothing about what is usual for the channel. */
    private static final int FRESH_AGE = DAY / 2;

    private static final int MAX_CHANNELS = 30;
    private static final int MAX_STORED_CHANNELS = 200;
    private static final int MAX_POSTS = 3;
    private static final int MAX_STORED_POSTS = 10;
    private static final int HISTORY_LIMIT = 50;
    private static final int MIN_USUAL_POSTS = 5;

    private static final int MAX_REQUESTS = 6;
    private static final int TIMEOUT = 10_000;
    private static final int RETRY_DELAY = 30_000;
    private static final int FIRST_CHECK_DELAY = 2_000;
    private static final int CHECK_PERIOD = 20_000;

    /** A post, or an album. */
    private static class Post {
        final long dialogId;
        final float score;
        /** Ascending ids. */
        final ArrayList<TLRPC.Message> messages;

        Post(long dialogId, float score, ArrayList<TLRPC.Message> messages) {
            this.dialogId = dialogId;
            this.score = score;
            this.messages = messages;
        }

        TLRPC.Message first() {
            return messages.get(0);
        }

        int lastId() {
            return messages.get(messages.size() - 1).id;
        }

        String key() {
            return dialogId + "_" + first().id;
        }

        boolean contains(int messageId) {
            for (int i = 0; i < messages.size(); i++) {
                if (messages.get(i).id == messageId) {
                    return true;
                }
            }
            return false;
        }
    }

    private final FeedController controller;

    /** Similar channels, the best first. */
    private final ArrayList<Long> channels = new ArrayList<>();
    private int channelsTime;
    private int postsTime;
    private final HashSet<Long> hidden = new HashSet<>();
    /** {@link Post#key} to the date of the post. */
    private final HashMap<String, Integer> seen = new HashMap<>();

    /** What was loaded: the posts of the channels that got more views than usual. */
    private ArrayList<Post> loadedPosts = new ArrayList<>();
    /** The posts pinned in the folder stay in it, whatever their age. */
    private ArrayList<Post> pinnedPosts = new ArrayList<>();
    /** What the folder shows, the oldest first. It does not change while the folder is open. Null while it is not known. */
    @Nullable
    private ArrayList<Post> shown;
    private int generation;

    private boolean fileLoaded;
    /** Newer posts have come for the open folder, they are shown the next time it is opened. */
    private boolean updated;
    /** The screens where the folder is open. */
    private final HashSet<Object> viewers = new HashSet<>();
    /** -1: to be counted. */
    private int unreadCount = -1;
    /** The file is being read, or the channels are being asked. */
    private boolean loading;
    private boolean failed;
    private int failures;
    private long lastAttempt;

    FeedRecommendations(FeedController controller, int num) {
        super(num);
        this.controller = controller;
    }

    // storage

    void load() {
        try {
            final String json = controller.getPreferences().getString(KEY_STATE, null);
            if (json == null) {
                return;
            }
            final JSONObject object = new JSONObject(json);
            channelsTime = object.optInt("channelsTime");
            postsTime = object.optInt("postsTime");
            JSONArray array = object.getJSONArray("channels");
            for (int i = 0; i < array.length(); i++) {
                channels.add(array.getLong(i));
            }
            array = object.getJSONArray("hidden");
            for (int i = 0; i < array.length(); i++) {
                hidden.add(array.getLong(i));
            }
            final JSONObject seenObject = object.getJSONObject("seen");
            for (Iterator<String> it = seenObject.keys(); it.hasNext(); ) {
                final String key = it.next();
                seen.put(key, seenObject.getInt(key));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void save() {
        try {
            final JSONObject object = new JSONObject();
            object.put("channelsTime", channelsTime);
            object.put("postsTime", postsTime);
            object.put("channels", new JSONArray(channels));
            object.put("hidden", new JSONArray(hidden));
            final JSONObject seenObject = new JSONObject();
            for (Map.Entry<String, Integer> entry : seen.entrySet()) {
                seenObject.put(entry.getKey(), entry.getValue());
            }
            object.put("seen", seenObject);
            controller.getPreferences().edit().putString(KEY_STATE, object.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private File getFile() {
        return new File(ApplicationLoader.getFilesDirFixed(), "feed_recommendations_" + currentAccount);
    }

    /** The posts are in a file of their own: Telegram's storage of messages does not know about pieces of channels it does not follow. */
    private void saveFile() {
        final ArrayList<Post> posts = new ArrayList<>(loadedPosts);
        final int pinnedFrom = posts.size();
        posts.addAll(pinnedPosts);
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final SerializedData data = new SerializedData();
            try {
                data.writeInt32(TLRPC.LAYER);
                data.writeInt32(pinnedFrom);
                data.writeInt32(posts.size());
                for (int i = 0; i < posts.size(); i++) {
                    final Post post = posts.get(i);
                    data.writeInt64(post.dialogId);
                    data.writeFloat(post.score);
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
            final ArrayList<Post> pinned = new ArrayList<>();
            boolean read = false;
            final File file = getFile();
            if (file.exists()) {
                SerializedData data = null;
                try {
                    data = new SerializedData(file);
                    if (data.readInt32(true) == TLRPC.LAYER) { // after an update of the app the posts are loaded anew
                        final int pinnedFrom = data.readInt32(true);
                        final int count = data.readInt32(true);
                        for (int i = 0; i < count; i++) {
                            final long dialogId = data.readInt64(true);
                            final float score = data.readFloat(true);
                            final int size = data.readInt32(true);
                            final ArrayList<TLRPC.Message> messages = new ArrayList<>();
                            for (int a = 0; a < size; a++) {
                                final SerializedData messageData = new SerializedData(data.readByteArray(true));
                                final TLRPC.Message message = TLRPC.Message.TLdeserialize(messageData, messageData.readInt32(true), true);
                                messageData.cleanup();
                                message.dialog_id = dialogId;
                                messages.add(message);
                            }
                            if (!messages.isEmpty()) {
                                (i < pinnedFrom ? loaded : pinned).add(new Post(dialogId, score, messages));
                            }
                        }
                        read = true;
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                    loaded.clear();
                    pinned.clear();
                } finally {
                    if (data != null) {
                        data.cleanup();
                    }
                }
            }
            final ArrayList<TLRPC.User> users = new ArrayList<>();
            final ArrayList<TLRPC.Chat> chats = new ArrayList<>();
            try {
                final ArrayList<Long> usersToLoad = new ArrayList<>();
                final ArrayList<Long> chatsToLoad = new ArrayList<>(chatIds);
                for (int i = 0; i < loaded.size() + pinned.size(); i++) {
                    final Post post = i < loaded.size() ? loaded.get(i) : pinned.get(i - loaded.size());
                    if (!chatsToLoad.contains(-post.dialogId)) {
                        chatsToLoad.add(-post.dialogId);
                    }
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
            final boolean fileRead = read;
            AndroidUtilities.runOnUIThread(() -> {
                if (loadSession != session) {
                    return;
                }
                getMessagesController().putUsers(users, true);
                getMessagesController().putChats(chats, true);
                fileLoaded = true;
                loadedPosts = loaded;
                pinnedPosts = pinned;
                if (!fileRead) {
                    postsTime = 0;
                }
                if (getActiveChannels().isEmpty()) {
                    channelsTime = 0; // none yet, or the chats are not on the device anymore
                }
                loading = false;
                final boolean stale = isStale();
                select();
                if (stale && shown.isEmpty()) {
                    shown = null; // nothing from the last time, it is being loaded
                }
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
        channels.clear();
        channelsTime = 0;
        postsTime = 0;
        hidden.clear();
        seen.clear();
        loadedPosts = new ArrayList<>();
        pinnedPosts = new ArrayList<>();
        shown = null;
        updated = false;
        unreadCount = -1;
        fileLoaded = false;
        loading = false;
        failed = false;
        failures = 0;
        lastAttempt = 0;
        generation++;
        getMessagesStorage().getStorageQueue().postRunnable(() -> getFile().delete());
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
        if (shown != null && viewers.size() == 1 && (updated || refresh)) {
            select(); // without the posts that were seen the last time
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
            if (!viewers.isEmpty()) {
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
        final int now = getConnectionsManager().getCurrentTime();
        return Math.abs(now - postsTime) >= POSTS_PERIOD || channels.isEmpty() && Math.abs(now - channelsTime) >= POSTS_PERIOD && hasSourceChannels();
    }

    private boolean canRecommend(long dialogId) {
        final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
        return ChatObject.isChannelAndNotMegaGroup(chat) && ChatObject.isNotInChat(chat) && !ChatObject.isKickedFromChat(chat) && !hidden.contains(dialogId);
    }

    /** The channels in use, the best first. */
    private ArrayList<Long> getActiveChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        for (int i = 0; i < channels.size() && result.size() < MAX_CHANNELS; i++) {
            if (canRecommend(channels.get(i))) {
                result.add(channels.get(i));
            }
        }
        return result;
    }

    public int getChannelsCount() {
        return getActiveChannels().size();
    }

    /** The channels of the user's own folders. */
    private ArrayList<Long> getSourceChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        for (MessagesController.DialogFilter folder : controller.getFolders()) {
            if (folder.id == FOLDER_ID) {
                continue;
            }
            for (long dialogId : controller.getChannels(folder.id)) {
                if (!result.contains(dialogId)) {
                    result.add(dialogId);
                }
            }
        }
        return result;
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

    private void send(TLObject request, OnResponse onResponse) {
        final int requestSession = session;
        final int[] requestId = new int[1];
        requestId[0] = getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (requestSession != session) {
                return;
            }
            requestIds.remove((Integer) requestId[0]);
            running--;
            restartTimeout();
            onResponse.run(error == null ? response : null);
            runQueue();
        }));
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
        final int now = getConnectionsManager().getCurrentTime();
        if (channels.isEmpty() || Math.abs(now - channelsTime) >= CHANNELS_PERIOD) {
            requestChannels();
        } else {
            requestPosts();
        }
    }

    /** Asks for channels similar to every one of the user's; those that are similar to several of them come first. */
    private void requestChannels() {
        final ArrayList<Long> sources = getSourceChannels();
        final HashMap<Long, Float> scores = new HashMap<>();
        final int[] answers = new int[1];
        for (long source : sources) {
            queue.add(() -> {
                final TLRPC.TL_channels_getChannelRecommendations req = new TLRPC.TL_channels_getChannelRecommendations();
                req.flags |= 1;
                req.channel = getMessagesController().getInputChannel(-source);
                send(req, response -> {
                    if (!(response instanceof TLRPC.messages_Chats)) {
                        return;
                    }
                    answers[0]++;
                    final ArrayList<TLRPC.Chat> chats = ((TLRPC.messages_Chats) response).chats;
                    getMessagesStorage().putUsersAndChats(null, chats, true, true);
                    getMessagesController().putChats(chats, false);
                    for (int i = 0; i < chats.size(); i++) {
                        final long dialogId = -chats.get(i).id;
                        final Float score = scores.get(dialogId);
                        // the place in the list decides only between channels that are similar to the same number of the user's
                        scores.put(dialogId, (score != null ? score : 0) + 1f + 0.01f * (chats.size() - i) / chats.size());
                    }
                });
            });
        }
        startQueue(() -> {
            if (sources.isEmpty() || answers[0] > 0) {
                final ArrayList<Long> found = new ArrayList<>();
                for (long dialogId : scores.keySet()) {
                    // hidden and joined ones are left out later: the user may change their mind
                    if (!sources.contains(dialogId) && ChatObject.isChannelAndNotMegaGroup(getMessagesController().getChat(-dialogId))) {
                        found.add(dialogId);
                    }
                }
                Collections.sort(found, (a, b) -> {
                    final int order = Float.compare(scores.get(b), scores.get(a));
                    return order != 0 ? order : Long.compare(b, a);
                });
                channels.clear();
                channels.addAll(found.subList(0, Math.min(found.size(), MAX_STORED_CHANNELS)));
                if (!sources.isEmpty() && answers[0] * 2 >= sources.size()) {
                    channelsTime = getConnectionsManager().getCurrentTime();
                } // otherwise the next refresh asks again
            } else if (channels.isEmpty()) {
                failed = true;
                onRefreshed();
                return;
            }
            requestPosts();
        });
    }

    private void requestPosts() {
        final ArrayList<Long> active = getActiveChannels();
        final HashMap<Long, ArrayList<Post>> received = new HashMap<>();
        for (long dialogId : active) {
            queue.add(() -> {
                final TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
                req.peer = getMessagesController().getInputPeer(dialogId);
                req.limit = HISTORY_LIMIT;
                send(req, response -> {
                    if (!(response instanceof TLRPC.messages_Messages)) {
                        return;
                    }
                    final TLRPC.messages_Messages history = (TLRPC.messages_Messages) response;
                    getMessagesStorage().putUsersAndChats(history.users, history.chats, true, true);
                    getMessagesController().putUsers(history.users, false);
                    getMessagesController().putChats(history.chats, false);
                    received.put(dialogId, selectPosts(dialogId, history.messages, getConnectionsManager().getCurrentTime()));
                });
            });
        }
        startQueue(() -> {
            if (!active.isEmpty() && received.isEmpty()) {
                failed = true;
            } else {
                final ArrayList<Post> posts = new ArrayList<>();
                for (Post post : loadedPosts) {
                    if (active.contains(post.dialogId) && !received.containsKey(post.dialogId)) {
                        posts.add(post); // this channel has not answered
                    }
                }
                for (ArrayList<Post> list : received.values()) {
                    posts.addAll(list);
                }
                loadedPosts = posts;
                postsTime = getConnectionsManager().getCurrentTime();
                saveFile();
            }
            onRefreshed();
        });
    }

    /** The recent posts that got more views than usual for this channel, the best first. */
    private static ArrayList<Post> selectPosts(long dialogId, ArrayList<TLRPC.Message> history, int now) {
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
        if (!posts.isEmpty() && posts.get(0).get(0).grouped_id != 0 && messages.size() >= HISTORY_LIMIT) {
            posts.remove(0); // the beginning of this album may be missing
        }
        final ArrayList<Integer> usual = new ArrayList<>();
        final ArrayList<Integer> all = new ArrayList<>();
        for (int i = 0; i < posts.size(); i++) {
            final int views = getViews(posts.get(i));
            all.add(views);
            if (now - posts.get(i).get(0).date >= FRESH_AGE) {
                usual.add(views);
            }
        }
        final ArrayList<Post> result = new ArrayList<>();
        if (all.isEmpty()) {
            return result;
        }
        final int median = getMedian(usual.size() >= MIN_USUAL_POSTS ? usual : all);
        for (int i = 0; i < posts.size(); i++) {
            final int views = getViews(posts.get(i));
            if (views > median && now - posts.get(i).get(0).date < POSTS_AGE) {
                result.add(new Post(dialogId, (float) views / Math.max(1, median), posts.get(i)));
            }
        }
        Collections.sort(result, (a, b) -> Float.compare(b.score, a.score));
        return new ArrayList<>(result.subList(0, Math.min(result.size(), MAX_STORED_POSTS)));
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

    /** Takes the posts to show out of the loaded ones: the seen ones go away. */
    private void select() {
        final int now = getConnectionsManager().getCurrentTime();
        for (Iterator<Integer> it = seen.values().iterator(); it.hasNext(); ) {
            if (now - it.next() > SEEN_PERIOD) {
                it.remove();
            }
        }
        final HashMap<Long, Integer> counts = new HashMap<>();
        for (Map.Entry<String, Integer> entry : seen.entrySet()) {
            if (now - entry.getValue() < POSTS_AGE) {
                final long dialogId = Long.parseLong(entry.getKey().substring(0, entry.getKey().indexOf('_')));
                final Integer count = counts.get(dialogId);
                counts.put(dialogId, count == null ? 1 : count + 1);
            }
        }
        keepPinnedPosts();
        final ArrayList<Post> posts = new ArrayList<>(pinnedPosts);
        for (int i = 0; i < loadedPosts.size(); i++) { // the best posts of a channel go first
            final Post post = loadedPosts.get(i);
            final Integer count = counts.get(post.dialogId);
            if (count != null && count >= MAX_POSTS || seen.containsKey(post.key()) || now - post.first().date >= POSTS_AGE ||
                    !canRecommend(post.dialogId) || find(pinnedPosts, post.dialogId, post.first().id) != null || isFiltered(post)) {
                continue;
            }
            counts.put(post.dialogId, count == null ? 1 : count + 1);
            posts.add(post);
        }
        Collections.sort(posts, (a, b) -> FeedController.comparePosts(a.first().date, a.dialogId, a.first().id, b.first().date, b.dialogId, b.first().id));
        shown = posts;
        updated = false;
        unreadCount = -1;
        generation++;
        controller.setPosition(FOLDER_ID, null);
        save();
    }

    /** Hidden posts do not take the places of others. */
    private boolean isFiltered(Post post) {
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

    @Nullable
    private static Post find(@Nullable ArrayList<Post> posts, long dialogId, int messageId) {
        for (int i = 0; posts != null && i < posts.size(); i++) {
            if (posts.get(i).dialogId == dialogId && posts.get(i).contains(messageId)) {
                return posts.get(i);
            }
        }
        return null;
    }

    private void keepPinnedPosts() {
        final ArrayList<Post> kept = new ArrayList<>();
        for (FeedController.Pin pin : controller.getPins(FOLDER_ID)) {
            Post post = find(shown, pin.dialogId, pin.messageId);
            if (post == null) {
                post = find(loadedPosts, pin.dialogId, pin.messageId);
            }
            if (post == null) {
                post = find(pinnedPosts, pin.dialogId, pin.messageId);
            }
            if (post != null) {
                kept.add(post);
            }
        }
        if (!kept.equals(pinnedPosts)) {
            pinnedPosts = kept;
            saveFile();
        }
    }

    ArrayList<Long> getChannels() {
        final ArrayList<Long> result = new ArrayList<>();
        if (shown == null) {
            return result;
        }
        for (int i = 0; i < shown.size(); i++) {
            result.add(shown.get(i).dialogId);
        }
        result.addAll(controller.getPinnedChannels(FOLDER_ID));
        final ArrayList<Long> channels = new ArrayList<>();
        for (long dialogId : result) {
            if (!channels.contains(dialogId) && getMessagesController().getChat(-dialogId) != null) {
                channels.add(dialogId);
            }
        }
        return channels;
    }

    boolean isPostVisible(long dialogId, int messageId) {
        return !hidden.contains(dialogId) && find(shown, dialogId, messageId) != null;
    }

    private boolean isSeen(Post post) {
        return seen.containsKey(post.key()) || pinnedPosts.contains(post);
    }

    /** The messages of the folder, the newest first. */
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
        int boundary = 0;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            if (shown.get(i).dialogId == dialogId && isSeen(shown.get(i))) {
                boundary = Math.max(boundary, shown.get(i).lastId());
            }
        }
        return boundary;
    }

    /** They leave the folder with the next refresh and do not come back. */
    void onPostsRead(long dialogId, int maxId) {
        boolean changed = false;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            final Post post = shown.get(i);
            if (post.dialogId == dialogId && post.first().id <= maxId) {
                changed |= seen.put(post.key(), post.first().date) == null;
            }
        }
        if (changed) {
            save();
            onUnreadChanged();
        }
    }

    /** All of them: the user is at the end, or has asked for it. */
    void markAsRead() {
        boolean changed = false;
        for (int i = 0; shown != null && i < shown.size(); i++) {
            changed |= !hidden.contains(shown.get(i).dialogId) && seen.put(shown.get(i).key(), shown.get(i).first().date) == null;
        }
        if (changed) {
            save();
            onUnreadChanged();
        }
    }

    private void onUnreadChanged() {
        unreadCount = -1;
        getNotificationCenter().postNotificationName(NotificationCenter.feedUnreadUpdated);
    }

    void onFiltersChanged() {
        unreadCount = -1;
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

    ArrayList<Long> getHidden() {
        return new ArrayList<>(hidden);
    }

    /** From a copy of the themes. */
    void setHidden(HashSet<Long> dialogIds, boolean replace) {
        if (replace) {
            hidden.clear();
        }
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

    // search, only in the posts that are shown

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
