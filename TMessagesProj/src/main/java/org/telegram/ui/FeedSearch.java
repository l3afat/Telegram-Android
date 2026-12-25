package org.telegram.ui;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * Search in the posts of a feed's folder: every channel is searched by the server, from the moment it was added to the
 * feed, and the results are merged by date, new ones first.
 */
public class FeedSearch extends BaseController {

    private static final int PAGE = 20;
    private static final int MAX_REQUESTS = 8;
    private static final int DELAY = 500;

    private static class Source {
        final long dialogId;
        final ArrayDeque<MessageObject> found = new ArrayDeque<>();
        int offsetId;
        int requestId;
        boolean ended;

        Source(long dialogId) {
            this.dialogId = dialogId;
        }
    }

    private final Runnable onUpdate;
    private final int classGuid;
    private final ArrayList<Source> sources = new ArrayList<>();
    private final ArrayList<MessageObject> results = new ArrayList<>();
    private final HashSet<String> albums = new HashSet<>();
    private Runnable startRunnable;
    private String query = "";
    private int generation;
    private int target;
    private int folderId;

    public FeedSearch(int account, int classGuid, Runnable onUpdate) {
        super(account);
        this.classGuid = classGuid;
        this.onUpdate = onUpdate;
    }

    public ArrayList<MessageObject> getResults() {
        return results;
    }

    public boolean isLoading() {
        if (startRunnable != null) {
            return true;
        }
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).requestId != 0) {
                return true;
            }
        }
        return false;
    }

    public String getQuery() {
        return query;
    }

    public void search(int folderId, ArrayList<Long> channels, String text) {
        if (TextUtils.equals(query, text)) {
            return;
        }
        cancel();
        query = text;
        this.folderId = folderId;
        if (!TextUtils.isEmpty(text)) {
            final ArrayList<Long> dialogIds = new ArrayList<>(channels);
            AndroidUtilities.runOnUIThread(startRunnable = () -> {
                startRunnable = null;
                for (long dialogId : dialogIds) {
                    sources.add(new Source(dialogId));
                }
                target = PAGE;
                pump();
            }, DELAY);
        }
        onUpdate.run();
    }

    public void loadMore() {
        if (!isLoading() && !sources.isEmpty() && target <= results.size()) {
            target = results.size() + PAGE;
            pump();
        }
    }

    public void cancel() {
        generation++;
        query = "";
        if (startRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(startRunnable);
            startRunnable = null;
        }
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).requestId != 0) {
                getConnectionsManager().cancelRequest(sources.get(i).requestId, true);
            }
        }
        sources.clear();
        results.clear();
        albums.clear();
    }

    /** Takes the newest post of all the channels until a page is full; it needs at least one post of every channel. */
    private void pump() {
        while (results.size() < target) {
            Source newest = null;
            int requests = 0;
            boolean waiting = false;
            for (int i = 0; i < sources.size(); i++) {
                final Source source = sources.get(i);
                if (source.requestId != 0) {
                    requests++;
                }
            }
            for (int i = 0; i < sources.size(); i++) {
                final Source source = sources.get(i);
                if (source.found.isEmpty()) {
                    if (!source.ended) {
                        waiting = true;
                        if (source.requestId == 0 && requests < MAX_REQUESTS) {
                            requests++;
                            load(source);
                        }
                    }
                } else if (newest == null || source.found.peek().messageOwner.date > newest.found.peek().messageOwner.date) {
                    newest = source;
                }
            }
            if (waiting || newest == null) {
                break;
            }
            final MessageObject messageObject = newest.found.poll();
            if (messageObject.getGroupId() == 0 || albums.add(newest.dialogId + "_" + messageObject.getGroupId())) {
                results.add(messageObject);
            }
        }
        onUpdate.run();
    }

    private void load(Source source) {
        final int requestGeneration = generation;
        final String requestQuery = query;
        final FeedController feed = FeedController.getInstance(currentAccount);
        final TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = getMessagesController().getInputPeer(source.dialogId);
        req.q = requestQuery;
        req.filter = new TLRPC.TL_inputMessagesFilterEmpty();
        req.limit = PAGE;
        req.offset_id = source.offsetId;
        req.min_id = feed.getBoundary(source.dialogId);
        source.requestId = getConnectionsManager().sendRequest(req, (response, error) -> {
            final ArrayList<MessageObject> loaded = new ArrayList<>();
            if (response instanceof TLRPC.messages_Messages) {
                final TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                for (int i = 0; i < res.messages.size(); i++) {
                    final MessageObject messageObject = new MessageObject(currentAccount, res.messages.get(i), false, true);
                    messageObject.setQuery(requestQuery);
                    loaded.add(messageObject);
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (requestGeneration != generation) {
                    return;
                }
                source.requestId = 0;
                if (response instanceof TLRPC.messages_Messages) {
                    final TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                    getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);
                    getMessagesController().putUsers(res.users, false);
                    getMessagesController().putChats(res.chats, false);
                    for (int i = 0; i < loaded.size(); i++) {
                        final MessageObject messageObject = loaded.get(i);
                        source.offsetId = source.offsetId == 0 ? messageObject.getId() : Math.min(source.offsetId, messageObject.getId());
                        if (!(messageObject.messageOwner instanceof TLRPC.TL_messageService) && feed.isPostVisible(source.dialogId, messageObject.getId()) && !feed.isPostFiltered(folderId, messageObject)) {
                            source.found.add(messageObject);
                        }
                    }
                    source.ended = loaded.size() < PAGE;
                } else {
                    source.ended = true;
                }
                pump();
            });
        });
        getConnectionsManager().bindRequestToGuid(source.requestId, classGuid);
    }
}
