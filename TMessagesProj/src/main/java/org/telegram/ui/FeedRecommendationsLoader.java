package org.telegram.ui;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.TimeZone;

/** The posts of {@link FeedRecommendations} are already chosen and on the device: they are only given to the screen page by page. */
public class FeedRecommendationsLoader extends FeedLoader {

    private static final int DAY = 24 * 60 * 60;

    private final int currentAccount;
    private final Delegate delegate;
    private boolean destroyed;
    private int generation;

    /** The last ones first. */
    private ArrayList<TLRPC.Message> source = new ArrayList<>();
    /** How many times the dates have gone back before the message: see {@link #setDay}. */
    private int[] turns = new int[0];
    /** What the screen has: from (inclusive), to (exclusive). */
    private int from, to;

    public FeedRecommendationsLoader(int currentAccount, Delegate delegate) {
        super(currentAccount, FeedRecommendations.FOLDER_ID, new ArrayList<>(), delegate);
        this.currentAccount = currentAccount;
        this.delegate = delegate;
    }

    private interface Condition {
        boolean check(TLRPC.Message message);
    }

    @Override
    public void destroy() {
        super.destroy();
        destroyed = true;
    }

    @Override
    public boolean hasNewer() {
        return from > 0;
    }

    @Override
    public void loadFirstUnread(int count, int loadIndex) {
        start();
        loadAround(findUnread(), count, loadIndex);
    }

    @Override
    public void loadEnd(int count, int loadIndex) {
        start();
        loadAround(-1, count, loadIndex);
    }

    @Override
    public void loadAround(long dialogId, int messageId, int count, int loadIndex) {
        start();
        final int index = findOldest(message -> message.dialog_id == dialogId && message.id == messageId);
        loadAround(index >= 0 ? index : findUnread(), count, loadIndex);
    }

    @Override
    public void loadAtDate(int date, int count, int loadIndex) {
        start();
        loadAround(findOldest(message -> message.date >= date), count, loadIndex);
    }

    @Override
    public void loadOlder(int count, int loadIndex) {
        load(LOAD_OLDER, loadIndex, to, expand(to + count, 1), -1);
    }

    @Override
    public void loadNewer(int count, int loadIndex) {
        load(LOAD_NEWER, loadIndex, expand(from - count, -1), from, -1);
    }

    private void start() {
        generation++;
        source = FeedController.getInstance(currentAccount).getRecommendations().getMessages();
        turns = new int[source.size()];
        final TimeZone zone = TimeZone.getDefault();
        long lastDay = 0;
        int count = 0;
        for (int i = source.size() - 1; i >= 0; i--) {
            final long date = source.get(i).date;
            final long day = (date + zone.getOffset(date * 1000L) / 1000) / DAY;
            if (day < lastDay) {
                count++;
            }
            lastDay = day;
            turns[i] = count;
        }
    }

    private int findUnread() {
        return findOldest(message -> message.unread);
    }

    private int findOldest(Condition condition) {
        for (int i = source.size() - 1; i >= 0; i--) {
            if (condition.check(source.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** The border of a page that does not go through an album. */
    private int expand(int index, int direction) {
        index = Math.max(0, Math.min(source.size(), index));
        while (index > 0 && index < source.size()) {
            final TLRPC.Message newer = source.get(index - 1);
            final TLRPC.Message older = source.get(index);
            if (newer.grouped_id == 0 || newer.grouped_id != older.grouped_id || newer.dialog_id != older.dialog_id) {
                break;
            }
            index += direction;
        }
        return index;
    }

    private void loadAround(int anchor, int count, int loadIndex) {
        from = to = 0;
        if (anchor < 0) {
            load(LOAD_AROUND, loadIndex, 0, expand(count, 1), -1);
        } else {
            load(LOAD_AROUND, loadIndex, expand(anchor - count, -1), expand(anchor + 1 + count / 2, 1), anchor);
        }
    }

    /**
     * New posts are after the seen ones even if they are older, so a day can be there twice. The screen keeps the posts of
     * a day together: for it these are different days.
     */
    private static void setDay(MessageObject message, int turns) {
        if (turns > 0) {
            message.dateKey = turns + "_" + message.dateKey;
            message.dateKeyInt += (turns % 20 + 1) * 100_000_000;
        }
    }

    private void load(int type, int loadIndex, int start, int end, int anchor) {
        final int loadGeneration = generation;
        final ArrayList<TLRPC.Message> page = new ArrayList<>(source.subList(start, Math.max(start, end)));
        final int[] pageTurns = turns;
        Utilities.globalQueue.postRunnable(() -> {
            final ArrayList<MessageObject> messages = new ArrayList<>();
            for (int i = 0; i < page.size(); i++) {
                final MessageObject message = new MessageObject(currentAccount, page.get(i), true, false);
                setDay(message, pageTurns[start + i]);
                messages.add(message);
            }
            FileLoader.getInstance(currentAccount).checkMediaExistance(messages);
            if (MessageObject.canCreateStripedThubms()) {
                for (int i = 0; i < messages.size(); i++) {
                    messages.get(i).createStrippedThumb();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || loadGeneration != generation) {
                    return; // the screen is already waiting for another load
                }
                if (type != LOAD_NEWER) {
                    to = end;
                }
                if (type != LOAD_OLDER) {
                    from = start;
                }
                findFilteredAlbums(messages);
                final ArrayList<MessageObject> posts = new ArrayList<>();
                MessageObject anchorObject = null;
                for (int i = 0; i < messages.size(); i++) {
                    if (isPost(messages.get(i))) {
                        posts.add(messages.get(i));
                        if (anchor >= 0 && start + i <= anchor) {
                            anchorObject = messages.get(i); // the nearest one after it, if the filters hide it now
                        }
                    }
                }
                final boolean olderEnded = to >= source.size();
                final boolean newerEnded = from <= 0;
                if (posts.isEmpty() && type == LOAD_OLDER && !olderEnded) {
                    loadOlder(page.size(), loadIndex); // the filters hide the whole page
                } else if (posts.isEmpty() && type == LOAD_NEWER && !newerEnded) {
                    loadNewer(page.size(), loadIndex);
                } else {
                    delegate.onFeedLoaded(type, loadIndex, posts, anchorObject, olderEnded, newerEnded);
                }
            });
        });
    }
}
