package org.telegram.ui;

import org.telegram.tlgen.*;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;

/**
 * How many media of one type a feed's theme has on every day: for the date slider, the calendar and the counters.
 * The server counts them only for one channel at a time, here the days of all the channels are put together. It does not know
 * the filters of the feed, so there can be a bit fewer posts than here.
 */
public class FeedMediaCalendar extends BaseController {

    private static final int DAY = 86400;
    private static final int MAX_REQUESTS = 4;
    private static final int MAX_PAGES = 30;

    public static class Day {
        /** Its beginning. */
        public final int date;
        public int count;
        /** How many media are newer. */
        public int startOffset;
        /** The newest one, null if it is not shown. */
        public TLRPC.Message message;

        Day(int date) {
            this.date = date;
        }

        public int getEndDate() {
            return date + DAY - 1;
        }
    }

    private static class Channel {
        final long dialogId;
        int offsetId;
        int pages;

        Channel(long dialogId) {
            this.dialogId = dialogId;
        }
    }

    /** New ones first. */
    public final ArrayList<Day> days = new ArrayList<>();
    /** The ones with media. */
    public final ArrayList<Long> channels = new ArrayList<>();
    public int total;
    public boolean loaded;

    private final int folderId;
    private final TLGen_MessagesFilter filter;
    private final int classGuid = ConnectionsManager.generateClassGuid();
    private final HashMap<Integer, Day> daysByDate = new HashMap<>();
    private final ArrayDeque<Channel> queue = new ArrayDeque<>();
    private final ArrayList<Runnable> callbacks = new ArrayList<>();
    private int requests;
    private boolean started;
    private boolean destroyed;
    private FeedMediaLoader localLoader;

    public FeedMediaCalendar(int account, int folderId, TLGen_MessagesFilter filter) {
        super(account);
        this.folderId = folderId;
        this.filter = filter;
    }

    /**
     * @param dialogIds the channels to ask
     * @param onLoaded  called later, not from here
     */
    public void load(ArrayList<Long> dialogIds, Runnable onLoaded) {
        if (loaded) {
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed) {
                    onLoaded.run();
                }
            });
            return;
        }
        callbacks.add(onLoaded);
        if (started) {
            return;
        }
        started = true;
        if (folderId == FeedRecommendations.FOLDER_ID) {
            // all of its posts are on the device
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) {
                    return;
                }
                localLoader = new FeedMediaLoader(currentAccount, folderId, filter, "");
                localLoader.load(Integer.MAX_VALUE, (messages, ended) -> {
                    for (int i = 0; i < messages.size(); i++) {
                        add(messages.get(i).date, 1, messages.get(i));
                    }
                    finish();
                });
            });
            return;
        }
        final FeedController feed = FeedController.getInstance(currentAccount);
        for (long dialogId : dialogIds) {
            if (feed.getTopMessageId(dialogId) > feed.getBoundary(dialogId) || feed.getTopMessageId(dialogId) <= 0) {
                queue.add(new Channel(dialogId));
            }
        }
        AndroidUtilities.runOnUIThread(this::request);
    }

    public void destroy() {
        destroyed = true;
        callbacks.clear();
        queue.clear();
        if (localLoader != null) {
            localLoader.destroy();
        }
        getConnectionsManager().cancelRequestsForGuid(classGuid);
    }

    private void request() {
        if (destroyed || loaded) {
            return;
        }
        while (requests < MAX_REQUESTS && !queue.isEmpty()) {
            requests++;
            request(queue.poll());
        }
        if (requests == 0) {
            finish();
        }
    }

    private void request(Channel channel) {
        final TLMethod_messages_getSearchResultsCalendar req = new TLMethod_messages_getSearchResultsCalendar();
        req.peer = getMessagesController().getInputPeer(channel.dialogId);
        req.filter = filter;
        req.offset_id = channel.offsetId;
        final int requestId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            requests--;
            if (response instanceof TLGen_messages_SearchResultsCalendar && addPage(channel, (TLGen_messages_SearchResultsCalendar) response)) {
                queue.addFirst(channel);
            }
            request();
        }));
        getConnectionsManager().bindRequestToGuid(requestId, classGuid);
    }

    /** @return whether there are older days to ask for */
    private boolean addPage(Channel channel, TLGen_messages_SearchResultsCalendar res) {
        getMessagesController().putUsers(res.users, false);
        getMessagesController().putChats(res.chats, false);
        final int boundary = FeedController.getInstance(currentAccount).getBoundary(channel.dialogId);
        boolean ended = res.periods.isEmpty() || res.messages.isEmpty();
        for (int i = 0; i < res.periods.size(); i++) {
            final TLGen_SearchResultsCalendarPeriod period = res.periods.get(i);
            if (period.max_msg_id <= boundary || period.date + DAY < FeedMediaLoader.FEED_START_DATE) {
                ended = true;
                continue;
            }
            int count = period.count;
            if (period.min_msg_id <= boundary) {
                // the feed starts in the middle of this day
                count = Math.max(1, Math.min(count, period.max_msg_id - boundary));
                ended = true;
            }
            TLRPC.Message message = null;
            for (int j = 0; j < res.messages.size(); j++) {
                final TLRPC.Message found = res.messages.get(j);
                if (found.id >= period.min_msg_id && found.id <= period.max_msg_id) {
                    message = found;
                    break;
                }
            }
            add(period.date, count, message);
            if (!channels.contains(channel.dialogId)) {
                channels.add(channel.dialogId);
            }
        }
        if (ended || ++channel.pages >= MAX_PAGES) {
            return false;
        }
        final int lastId = res.messages.get(res.messages.size() - 1).id;
        if (channel.offsetId != 0 && lastId >= channel.offsetId) {
            return false;
        }
        channel.offsetId = lastId;
        return true;
    }

    private void add(int date, int count, TLRPC.Message message) {
        final int start = date / DAY * DAY;
        Day day = daysByDate.get(start);
        if (day == null) {
            daysByDate.put(start, day = new Day(start));
        }
        day.count += count;
        if (message != null && (day.message == null || message.date > day.message.date) && isShown(message)) {
            day.message = message;
        }
    }

    private boolean isShown(TLRPC.Message message) {
        final FeedController feed = FeedController.getInstance(currentAccount);
        return !(message instanceof TLRPC.TL_messageEmpty) && feed.isPostVisible(folderId, MessageObject.getDialogId(message), message.id) &&
            !feed.isPostFiltered(folderId, new MessageObject(currentAccount, message, false, false));
    }

    private void finish() {
        days.addAll(daysByDate.values());
        Collections.sort(days, (a, b) -> Integer.compare(b.date, a.date));
        for (int i = 0; i < days.size(); i++) {
            days.get(i).startOffset = total;
            total += days.get(i).count;
        }
        loaded = true;
        final ArrayList<Runnable> loadedCallbacks = new ArrayList<>(callbacks);
        callbacks.clear();
        for (int i = 0; i < loadedCallbacks.size(); i++) {
            loadedCallbacks.get(i).run();
        }
    }

    // the calendar screen: it expects the answer of the server for one chat

    public TLGen_messages_SearchResultsCalendar toServerResult() {
        final TLGen_messages_SearchResultsCalendar res = new TLGen_messages_SearchResultsCalendar();
        res.min_date = days.isEmpty() ? getConnectionsManager().getCurrentTime() : days.get(days.size() - 1).date + DAY / 2;
        for (int i = 0; i < days.size(); i++) {
            final Day day = days.get(i);
            if (day.message != null) {
                final TLGen_SearchResultsCalendarPeriod period = new TLGen_SearchResultsCalendarPeriod();
                period.date = day.date + DAY / 2;
                period.count = day.count;
                period.min_msg_id = period.max_msg_id = day.message.id;
                res.periods.add(period);
                res.messages.add(day.message);
            }
        }
        return res;
    }

    /** @param endOffset the sum of the counts of the days up to this one, as the calendar has it */
    public int getServerResultDay(int endOffset) {
        int offset = 0;
        for (int i = 0; i < days.size(); i++) {
            if (days.get(i).message != null) {
                offset += days.get(i).count;
                if (offset >= endOffset) {
                    return i;
                }
            }
        }
        return -1;
    }
}
