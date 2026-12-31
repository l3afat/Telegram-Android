package org.telegram.ui;

import org.telegram.tlgen.*;
import org.telegram.ui.Cells.Messages.ChatItemType;
import androidx.collection.LongSparseArray;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * Merges the posts of a feed folder's channels into one history ordered by date. The posts themselves are loaded by
 * {@link MessagesController#loadMessages}, exactly as a channel's own screen loads them, page by page and channel by channel.
 */
public class FeedLoader implements NotificationCenter.NotificationCenterDelegate {

    public static final int LOAD_OLDER = 0;
    public static final int LOAD_NEWER = 1;
    /** A fresh history around the first unread post, a given post or the end. */
    public static final int LOAD_AROUND = 3;

    private static final int CHANNEL_PAGE = 20;
    private static final int MAX_REQUESTS = 8;
    private static final long RETRY_DELAY = 2000;

    public interface Delegate {
        /**
         * @param messages newest first, as in {@link NotificationCenter#messagesDidLoad}
         * @param anchor LOAD_AROUND: the post to open the feed at, null if the feed opens at its end
         */
        void onFeedLoaded(int type, int loadIndex, ArrayList<MessageObject> messages, MessageObject anchor, boolean olderEnded, boolean newerEnded);
    }

    private class Stream {
        final Channel channel;
        final boolean older;
        /** Posts that were loaded but not shown yet, the nearest to the shown ones first. */
        final ArrayList<MessageObject> buffer = new ArrayList<>();
        int cursor;
        int cursorDate;
        boolean fromEnd;
        boolean ended;
        boolean loading;
        boolean skipCache;

        Stream(Channel channel, boolean older) {
            this.channel = channel;
            this.older = older;
        }

        boolean isEnded() {
            if (channel.unavailable) {
                return true;
            }
            if (!fromEnd) {
                cursor = controller.skipHidden(channel.dialogId, cursor, older);
            }
            if (older) {
                return ended || !fromEnd && cursor <= controller.getBoundary(channel.dialogId) + 1;
            }
            final int top = getTopMessageId(channel.dialogId);
            return top > 0 ? cursor >= top || ended && endedAtTop == top : ended;
        }

        int endedAtTop;

        void setEnded() {
            ended = true;
            endedAtTop = getTopMessageId(channel.dialogId);
        }

        /** The nearest post is known together with its whole album. */
        boolean isReady() {
            if (isEnded()) {
                return true;
            }
            if (buffer.isEmpty()) {
                return false;
            }
            final long groupId = buffer.get(0).getGroupId();
            return groupId == 0 || buffer.get(buffer.size() - 1).getGroupId() != groupId;
        }
    }

    private class Channel {
        final long dialogId;
        final Stream older = new Stream(this, true);
        final Stream newer = new Stream(this, false);
        /** Ids of the loaded messages. The value is null for posts and the message itself for what the feed does not show. */
        final TreeMap<Integer, MessageObject> known = new TreeMap<>();
        boolean unavailable;
        boolean dateFound;

        void addKnown(MessageObject message) {
            known.put(message.getId(), message.messageOwner instanceof TLRPC.TL_messageService ? message : null);
        }

        Channel(long dialogId) {
            this.dialogId = dialogId;
        }
    }

    private static class Request {
        final Stream stream;
        final int loadIndex;

        Request(Stream stream, int loadIndex) {
            this.stream = stream;
            this.loadIndex = loadIndex;
        }
    }

    private final int currentAccount;
    private final int folderId;
    private final FeedController controller;
    private final Delegate delegate;
    private final int classGuid = ConnectionsManager.generateClassGuid();
    private final ArrayList<Channel> channels = new ArrayList<>();
    private final LongSparseArray<Channel> channelsById = new LongSparseArray<>();
    private final ArrayList<Request> requests = new ArrayList<>();
    private final ArrayDeque<Stream> queue = new ArrayDeque<>();
    private int lastRequestIndex = 1;
    private boolean destroyed;

    private static final int PHASE_IDLE = 0;
    private static final int PHASE_ANCHOR = 1;
    private static final int PHASE_SPLIT = 2;
    private static final int PHASE_OLDER = 3;
    private static final int PHASE_NEWER = 4;
    private static final int PHASE_DATE = 5;

    // the page that is being put together
    private int phase;
    /** Loads that wait for the current one: {type, count, loadIndex}. */
    private final ArrayDeque<int[]> pending = new ArrayDeque<>();
    private int loadType;
    private int loadIndex;
    private int loadCount;
    /** Newest first. */
    private final ArrayList<MessageObject> olderPage = new ArrayList<>();
    /** Oldest first. */
    private final ArrayList<MessageObject> newerPage = new ArrayList<>();

    // LOAD_AROUND: the first of the newer posts, null if there are none
    private MessageObject anchor;
    private boolean anchorAtEnd;
    private long anchorDialogId;
    private int anchorDate;

    public FeedLoader(int currentAccount, int folderId, ArrayList<Long> dialogIds, Delegate delegate) {
        this.currentAccount = currentAccount;
        this.folderId = folderId;
        this.controller = FeedController.getInstance(currentAccount);
        this.delegate = delegate;
        for (long dialogId : dialogIds) {
            final Channel channel = new Channel(dialogId);
            channels.add(channel);
            channelsById.put(dialogId, channel);
        }
        final NotificationCenter center = NotificationCenter.getInstance(currentAccount);
        center.addObserver(this, NotificationCenter.messagesDidLoad);
        center.addObserver(this, NotificationCenter.loadingMessagesFailed);
        center.addObserver(this, NotificationCenter.messagesDeleted);
        center.addObserver(this, NotificationCenter.replaceMessagesObjects);
        center.addObserver(this, NotificationCenter.feedPostsHidden);
    }

    public void destroy() {
        destroyed = true;
        final NotificationCenter center = NotificationCenter.getInstance(currentAccount);
        center.removeObserver(this, NotificationCenter.messagesDidLoad);
        center.removeObserver(this, NotificationCenter.loadingMessagesFailed);
        center.removeObserver(this, NotificationCenter.messagesDeleted);
        center.removeObserver(this, NotificationCenter.replaceMessagesObjects);
        center.removeObserver(this, NotificationCenter.feedPostsHidden);
        ConnectionsManager.getInstance(currentAccount).cancelRequestsForGuid(classGuid);
        AndroidUtilities.cancelRunOnUIThread(retryRunnable);
    }

    private int getTopMessageId(long dialogId) {
        return controller.getTopMessageId(dialogId);
    }

    private static int compare(MessageObject a, MessageObject b) {
        return FeedController.comparePosts(a.messageOwner.date, a.getDialogId(), a.getId(), b.messageOwner.date, b.getDialogId(), b.getId());
    }

    // requests of the screen

    /** The first unread post of the folder, or its end when everything is read. */
    public void loadFirstUnread(int count, int loadIndex) {
        startAround(count, loadIndex, 0, 0, !hasUnread(), 0);
    }

    public void loadEnd(int count, int loadIndex) {
        startAround(count, loadIndex, 0, 0, true, 0);
    }

    public void loadAround(long dialogId, int messageId, int count, int loadIndex) {
        startAround(count, loadIndex, dialogId, messageId, false, 0);
    }

    /** The first post that is not older than the date. */
    public void loadAtDate(int date, int count, int loadIndex) {
        startAround(count, loadIndex, 0, 0, false, date);
    }

    private boolean hasUnread() {
        for (int i = 0; i < channels.size(); i++) {
            if (controller.getReadBoundary(folderId, channels.get(i).dialogId) < getTopMessageId(channels.get(i).dialogId)) {
                return true;
            }
        }
        return false;
    }

    private void startAround(int count, int loadIndex, long dialogId, int messageId, boolean atEnd, int date) {
        ConnectionsManager.getInstance(currentAccount).cancelRequestsForGuid(classGuid);
        AndroidUtilities.cancelRunOnUIThread(retryRunnable);
        requests.clear();
        queue.clear();
        pending.clear();
        olderPage.clear();
        newerPage.clear();
        for (int i = 0; i < channels.size(); i++) {
            final long id = channels.get(i).dialogId;
            final Channel channel = new Channel(id);
            channel.unavailable = channels.get(i).unavailable;
            channels.set(i, channel);
            channelsById.put(id, channel);
            if (atEnd) {
                channel.newer.cursor = Math.max(0, getTopMessageId(id));
                channel.older.fromEnd = getTopMessageId(id) > controller.getBoundary(id) || getTopMessageId(id) <= 0;
                channel.older.ended = !channel.older.fromEnd;
            } else {
                channel.newer.cursor = id == dialogId ? messageId - 1 : controller.getReadBoundary(folderId, id);
                channel.older.cursor = channel.newer.cursor + 1;
                channel.older.cursorDate = Integer.MAX_VALUE;
            }
        }
        anchorAtEnd = atEnd;
        anchorDialogId = dialogId;
        anchorDate = date;
        anchor = null;
        start(LOAD_AROUND, count, loadIndex);
    }

    public void loadOlder(int count, int loadIndex) {
        start(LOAD_OLDER, count, loadIndex);
    }

    public void loadNewer(int count, int loadIndex) {
        start(LOAD_NEWER, count, loadIndex);
    }

    private void start(int type, int count, int index) {
        if (type != LOAD_AROUND && phase != PHASE_IDLE) {
            pending.add(new int[]{type, count, index});
            return;
        }
        loadType = type;
        phase = type == LOAD_NEWER ? PHASE_NEWER : type == LOAD_OLDER || anchorAtEnd ? PHASE_OLDER : anchorDate != 0 ? PHASE_DATE : PHASE_ANCHOR;
        loadCount = count;
        loadIndex = index;
        AndroidUtilities.runOnUIThread(this::proceed);
    }

    /** Posts that came while the end of the feed is shown were added to the screen without the loader. */
    public void onNewPosts(long dialogId, ArrayList<MessageObject> messages) {
        final Channel channel = channelsById.get(dialogId);
        if (channel == null) {
            return;
        }
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getId() > 0) {
                channel.newer.cursor = Math.max(channel.newer.cursor, messages.get(i).getId());
                channel.addKnown(messages.get(i));
            }
        }
        readServiceMessages(channel);
    }

    // merging

    private void proceed() {
        if (phase == PHASE_IDLE || destroyed) {
            return;
        }
        if (phase == PHASE_DATE) {
            if (!findDate()) {
                return;
            }
            phase = PHASE_ANCHOR;
        }
        if (phase == PHASE_ANCHOR) {
            if (!resolveAnchor()) {
                return;
            }
            phase = PHASE_SPLIT;
        }
        if (phase == PHASE_SPLIT) {
            if (!splitAtAnchor()) {
                return;
            }
            phase = PHASE_OLDER;
        }
        if (phase == PHASE_OLDER) {
            if (!fillPage(true, olderPage, loadType == LOAD_AROUND && anchor != null ? loadCount / 2 : loadCount)) {
                return;
            }
            if (loadType == LOAD_AROUND) {
                phase = PHASE_NEWER;
            }
        }
        if (phase == PHASE_NEWER) {
            if (!fillPage(false, newerPage, anchorAtEnd ? 0 : loadCount)) {
                return;
            }
        }
        finish();
    }

    /** Moves every channel to its first post that is not older than the date. */
    private boolean findDate() {
        boolean ready = true;
        for (int i = 0; i < channels.size(); i++) {
            final Channel channel = channels.get(i);
            if (!channel.dateFound && !channel.unavailable) {
                request(channel.newer);
                ready = false;
            }
        }
        return ready;
    }

    private void onDateLoaded(Channel channel, ArrayList<MessageObject> messages) {
        channel.newer.loading = false;
        channel.dateFound = true;
        int last = 0;
        int first = 0;
        for (int i = 0; i < messages.size(); i++) {
            final int id = messages.get(i).getId();
            if (id <= 0) {
                continue;
            }
            if (messages.get(i).messageOwner.date < anchorDate) {
                last = Math.max(last, id);
            } else if (first == 0 || id < first) {
                first = id;
            }
        }
        channel.newer.cursor = Math.max(controller.getBoundary(channel.dialogId), first != 0 ? first - 1 : last);
        channel.older.cursor = channel.newer.cursor + 1;
    }

    /** Finds the date that separates the older posts from the newer ones. */
    private boolean resolveAnchor() {
        boolean ready = true;
        for (int i = 0; i < channels.size(); i++) {
            final Stream newer = channels.get(i).newer;
            if ((anchorDialogId == 0 || anchorDialogId == channels.get(i).dialogId) && !newer.isReady()) {
                request(newer);
                ready = false;
            }
        }
        if (!ready) {
            return false;
        }
        for (int i = 0; i < channels.size(); i++) {
            final Stream newer = channels.get(i).newer;
            if ((anchorDialogId == 0 || anchorDialogId == channels.get(i).dialogId) && !newer.buffer.isEmpty()) {
                final MessageObject message = newer.buffer.get(0);
                if (anchor == null || compare(message, anchor) < 0) {
                    anchor = message;
                }
            }
        }
        return true;
    }

    private boolean isBeforeAnchor(MessageObject message) {
        if (anchor == null) {
            return true;
        }
        if (message.getDialogId() == anchor.getDialogId()) {
            if (anchor.getGroupId() != 0 && message.getGroupId() == anchor.getGroupId()) {
                return false;
            }
            return message.getId() < anchor.getId();
        }
        return compare(message, anchor) < 0;
    }

    private boolean splitAtAnchor() {
        boolean ready = true;
        for (int i = 0; i < channels.size(); i++) {
            final Stream older = channels.get(i).older;
            final Stream newer = channels.get(i).newer;
            while (!newer.buffer.isEmpty() && isBeforeAnchor(newer.buffer.get(0))) {
                older.buffer.add(0, newer.buffer.remove(0));
            }
            while (!older.buffer.isEmpty() && !isBeforeAnchor(older.buffer.get(0))) {
                newer.buffer.add(0, older.buffer.remove(0));
            }
            if (older.buffer.isEmpty() && !older.isEnded()) {
                request(older);
                ready = false;
            }
            if (newer.buffer.isEmpty() && !newer.isEnded()) {
                request(newer);
                ready = false;
            }
        }
        return ready;
    }

    private boolean fillPage(boolean older, ArrayList<MessageObject> page, int count) {
        while (page.size() < count) {
            boolean ready = true;
            Stream next = null;
            for (int i = 0; i < channels.size(); i++) {
                final Stream stream = older ? channels.get(i).older : channels.get(i).newer;
                if (!stream.isReady()) {
                    request(stream);
                    ready = false;
                } else if (!stream.buffer.isEmpty()) {
                    if (next == null || (compare(stream.buffer.get(0), next.buffer.get(0)) > 0) == older) {
                        next = stream;
                    }
                }
            }
            if (!ready) {
                return false;
            }
            if (next == null) {
                return true;
            }
            // an album is never torn apart: neither by a page's end nor by another channel's post
            final long groupId = next.buffer.get(0).getGroupId();
            do {
                page.add(next.buffer.remove(0));
            } while (groupId != 0 && !next.buffer.isEmpty() && next.buffer.get(0).getGroupId() == groupId);
        }
        return true;
    }

    private void finish() {
        phase = PHASE_IDLE;
        boolean olderEnded = true;
        boolean newerEnded = true;
        for (int i = 0; i < channels.size(); i++) {
            final Channel channel = channels.get(i);
            olderEnded &= channel.older.buffer.isEmpty() && channel.older.isEnded();
            newerEnded &= channel.newer.buffer.isEmpty() && channel.newer.isEnded();
        }
        final ArrayList<MessageObject> messages = new ArrayList<>(newerPage);
        Collections.reverse(messages);
        messages.addAll(olderPage);
        newerPage.clear();
        olderPage.clear();
        for (int i = 0; i < channels.size(); i++) {
            readServiceMessages(channels.get(i));
        }
        delegate.onFeedLoaded(loadType, loadIndex, messages, anchor, olderEnded, newerEnded);
        if (phase == PHASE_IDLE && !pending.isEmpty()) {
            final int[] next = pending.poll();
            start(next[0], next[1], next[2]);
        }
    }

    // loading

    private void request(Stream stream) {
        if (stream.loading) {
            return;
        }
        stream.loading = true;
        queue.add(stream);
        sendRequests();
    }

    private void sendRequests() {
        while (requests.size() < MAX_REQUESTS && !queue.isEmpty()) {
            final Stream stream = queue.poll();
            final int index = lastRequestIndex++;
            requests.add(new Request(stream, index));
            if (phase == PHASE_DATE) {
                MessagesController.getInstance(currentAccount).loadMessages(stream.channel.dialogId, 0, false, CHANNEL_PAGE, 0, anchorDate, true, 0, classGuid, 4, 0, 0, 0, 0, index, false);
                continue;
            }
            final int maxId;
            final int date;
            if (stream.older) {
                maxId = stream.fromEnd ? 0 : stream.cursor;
                date = stream.fromEnd ? 0 : stream.cursorDate;
            } else {
                maxId = Math.max(1, stream.cursor);
                date = 0;
            }
            MessagesController.getInstance(currentAccount).loadMessages(stream.channel.dialogId, 0, false, CHANNEL_PAGE, maxId, 0, !stream.skipCache, date, classGuid, stream.older ? 0 : 1, 0, 0, 0, 0, index, false);
        }
    }

    private void onLoaded(Stream stream, ArrayList<MessageObject> messages, boolean isCache) {
        stream.loading = false;
        final ArrayList<MessageObject> sorted = new ArrayList<>(messages);
        Collections.sort(sorted, (a, b) -> stream.older ? Integer.compare(b.getId(), a.getId()) : Integer.compare(a.getId(), b.getId()));
        findFilteredAlbums(sorted);
        boolean progress = false;
        for (int i = 0; i < sorted.size(); i++) {
            final MessageObject message = sorted.get(i);
            final int id = message.getId();
            if (id <= 0 || !stream.fromEnd && (stream.older ? id >= stream.cursor : id <= stream.cursor)) {
                continue;
            }
            if (stream.fromEnd) {
                stream.fromEnd = false;
                stream.channel.newer.cursor = Math.max(stream.channel.newer.cursor, id);
            }
            progress = true;
            stream.cursor = id;
            stream.cursorDate = message.messageOwner.date;
            stream.channel.addKnown(message);
            if (isPost(message)) {
                stream.buffer.add(message);
            }
        }
        // the text that hides an album may come after its first photos
        removeFromBuffers(stream.channel, message -> message.getGroupId() != 0 && isFiltered(message));
        if (progress) {
            stream.skipCache = false;
        } else if (isCache) {
            stream.skipCache = true; // the device has nothing more here, the server may have
        } else {
            stream.skipCache = false;
            stream.setEnded();
        }
    }

    /** The feed consists of posts: "channel photo changed" and the like stay in the channel, as do the posts hidden from the feed. */
    public boolean isPost(MessageObject message) {
        return !isFiltered(message) && message.getId() > 0 && !(message.messageOwner instanceof TLRPC.TL_messageService) && message.contentType == ChatItemType.MESSAGE && controller.isPostVisible(folderId, message.getDialogId(), message.getId());
    }

    public boolean isFiltered(MessageObject message) {
        return controller.isPostFiltered(folderId, message);
    }

    /** The text of an album is on one of its photos, and hides them all. */
    public void findFilteredAlbums(ArrayList<MessageObject> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getGroupId() != 0) {
                isFiltered(messages.get(i));
            }
        }
    }

    /** Service messages are not shown, but Telegram counts them as unread: they are read together with the posts before them. */
    private void readServiceMessages(Channel channel) {
        final int readBoundary = controller.getReadBoundary(folderId, channel.dialogId);
        if (channel.older.fromEnd || channel.older.cursor - 1 > readBoundary) {
            return; // there may be unread posts that are not loaded yet
        }
        MessageObject last = null;
        int count = 0;
        for (Map.Entry<Integer, MessageObject> entry : channel.known.tailMap(readBoundary, false).entrySet()) {
            if (entry.getValue() == null) {
                break;
            }
            last = entry.getValue();
            count++;
        }
        if (last != null) {
            controller.onPostsRead(folderId, channel.dialogId, last.getId(), last.messageOwner.date, count);
        }
    }

    /** There are posts after the shown ones that are not on the screen yet. */
    public boolean hasNewer() {
        if (phase != PHASE_IDLE || !pending.isEmpty()) {
            return true;
        }
        for (int i = 0; i < channels.size(); i++) {
            if (!channels.get(i).newer.buffer.isEmpty() || !channels.get(i).newer.isEnded()) {
                return true;
            }
        }
        return false;
    }

    public void onPostsRead(long dialogId) {
        final Channel channel = channelsById.get(dialogId);
        if (channel != null) {
            readServiceMessages(channel);
        }
    }

    private final Runnable retryRunnable = this::proceed;

    private void removeFromBuffers(Channel channel, Predicate predicate) {
        for (int a = 0; a < 4; a++) {
            final ArrayList<MessageObject> list = a == 0 ? channel.older.buffer : a == 1 ? channel.newer.buffer : a == 2 ? olderPage : newerPage;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).getDialogId() == channel.dialogId && predicate.test(list.get(i))) {
                    list.remove(i);
                }
            }
        }
    }

    private interface Predicate {
        boolean test(MessageObject message);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.messagesDidLoad) {
            if ((Integer) args[10] != classGuid) {
                return;
            }
            final int index = (Integer) args[11];
            for (int i = 0; i < requests.size(); i++) {
                final Request request = requests.get(i);
                if (request.loadIndex == index) {
                    requests.remove(i);
                    if (phase == PHASE_DATE) {
                        onDateLoaded(request.stream.channel, (ArrayList<MessageObject>) args[2]);
                    } else {
                        onLoaded(request.stream, (ArrayList<MessageObject>) args[2], (Boolean) args[3]);
                    }
                    sendRequests();
                    proceed();
                    break;
                }
            }
        } else if (id == NotificationCenter.loadingMessagesFailed) {
            if ((Integer) args[0] != classGuid) {
                return;
            }
            if (args[1] instanceof TLMethod_messages_getHistory && args[2] instanceof TLRPC.TL_error && ((TLRPC.TL_error) args[2]).code >= 400 && ((TLRPC.TL_error) args[2]).code < 420) {
                // the channel is not available anymore: the others go on without it
                final Channel channel = channelsById.get(-((TLMethod_messages_getHistory) args[1]).peer.channel_id);
                if (channel != null) {
                    channel.unavailable = true;
                }
            }
            for (int i = 0; i < requests.size(); i++) {
                requests.get(i).stream.loading = false;
            }
            for (Stream stream : queue) {
                stream.loading = false;
            }
            requests.clear();
            queue.clear();
            AndroidUtilities.cancelRunOnUIThread(retryRunnable);
            AndroidUtilities.runOnUIThread(retryRunnable, RETRY_DELAY);
        } else if (id == NotificationCenter.messagesDeleted) {
            if ((Boolean) args[2]) {
                return;
            }
            final Channel channel = channelsById.get(-(Long) args[1]);
            if (channel != null) {
                final ArrayList<Integer> ids = (ArrayList<Integer>) args[0];
                removeFromBuffers(channel, message -> ids.contains(message.getId()));
                proceed();
            }
        } else if (id == NotificationCenter.feedPostsHidden) {
            final Channel channel = channelsById.get((Long) args[0]);
            if (channel != null) {
                removeFromBuffers(channel, message -> !controller.isPostVisible(folderId, message.getDialogId(), message.getId()));
                proceed();
            }
        } else if (id == NotificationCenter.replaceMessagesObjects) {
            final Channel channel = channelsById.get((Long) args[0]);
            if (channel != null) {
                final ArrayList<MessageObject> messages = (ArrayList<MessageObject>) args[1];
                for (MessageObject message : messages) {
                    replace(channel.older.buffer, message);
                    replace(channel.newer.buffer, message);
                }
            }
        }
    }

    private static void replace(ArrayList<MessageObject> list, MessageObject message) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).getId() == message.getId() && list.get(i).getGroupId() == message.getGroupId()) {
                list.set(i, message);
            }
        }
    }
}
