package org.telegram.ui;

import org.telegram.tlgen.*;
import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;

/**
 * The search of a chat, in the posts of a feed's folder: every channel is searched by the server, from the moment it was
 * added to the feed, and the results are merged by date, new ones first. They are kept and shown where the ones of a chat
 * are, see {@link org.telegram.messenger.MediaDataController#setFeedSearchResults}.
 */
public class FeedSearch extends BaseController {

    private static final int PAGE = 20;
    private static final int MAX_REQUESTS = 8;

    private static class Source {
        final long dialogId;
        final ArrayDeque<MessageObject> found = new ArrayDeque<>();
        int offsetId;
        int requestId;
        boolean ended;
        /** What the server has besides the loaded: a channel's exact number is known when it is loaded to the end. */
        int notLoadedCount;

        Source(long dialogId) {
            this.dialogId = dialogId;
        }
    }

    private final int classGuid;
    private final int folderId;
    private final ArrayList<Source> sources = new ArrayList<>();
    private final ArrayList<MessageObject> results = new ArrayList<>();
    private String query = "";
    private int generation;
    private int target;
    private boolean loading;
    private boolean firstPage;
    private boolean jumpToMessage;

    public FeedSearch(int account, int classGuid, int folderId) {
        super(account);
        this.classGuid = classGuid;
        this.folderId = folderId;
    }

    public void search(String text, boolean jump) {
        cancel();
        getMediaDataController().clearFoundMessageObjects();
        getNotificationCenter().postNotificationName(NotificationCenter.chatSearchResultsLoading, classGuid);
        if (TextUtils.isEmpty(text)) {
            return;
        }
        query = text;
        if (folderId == FeedRecommendations.FOLDER_ID) {
            findRecommendations();
        } else {
            for (long dialogId : FeedController.getInstance(currentAccount).getChannels(folderId)) {
                sources.add(new Source(dialogId));
            }
        }
        firstPage = true;
        load(jump);
    }

    /** All the posts of this folder are on the device. */
    private void findRecommendations() {
        final boolean isHashtag = query.trim().startsWith("#") || query.trim().startsWith("$");
        final Source source = new Source(0);
        source.ended = true;
        for (TLRPC.Message message : FeedController.getInstance(currentAccount).getRecommendations().search(query)) {
            final MessageObject messageObject = new MessageObject(currentAccount, message, null, null, null, null, null, true, true, 0, false, false, false);
            if (messageObject.hasValidGroupId()) {
                messageObject.isPrimaryGroupMessage = true;
            }
            messageObject.setQuery(query, !isHashtag);
            if (!FeedController.getInstance(currentAccount).isPostFiltered(folderId, messageObject)) {
                source.found.add(messageObject);
            }
        }
        sources.add(source);
    }

    /** @param jump to go to the next post when it is loaded */
    public void loadMore(boolean jump) {
        if (loading) {
            jumpToMessage |= jump;
        } else if (!isEnded()) {
            load(jump);
        }
    }

    public void cancel() {
        generation++;
        for (int i = 0; i < sources.size(); i++) {
            if (sources.get(i).requestId != 0) {
                getConnectionsManager().cancelRequest(sources.get(i).requestId, true);
            }
        }
        sources.clear();
        results.clear();
        loading = false;
        query = "";
    }

    public boolean isFound(MessageObject message) {
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i).getId() == message.getId() && results.get(i).getDialogId() == message.getDialogId()) {
                return true;
            }
        }
        return false;
    }

    private boolean isEnded() {
        for (int i = 0; i < sources.size(); i++) {
            if (!sources.get(i).ended || !sources.get(i).found.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private void load(boolean jump) {
        loading = true;
        jumpToMessage = jump;
        target = results.size() + PAGE;
        pump();
    }

    /** Takes the newest post of all the channels until a page is full; it needs at least one post of every channel. */
    private void pump() {
        final int shown = target - PAGE;
        while (results.size() < target) {
            Source newest = null;
            int requests = 0;
            boolean waiting = false;
            for (int i = 0; i < sources.size(); i++) {
                if (sources.get(i).requestId != 0) {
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
                            request(source);
                        }
                    }
                } else if (newest == null || source.found.peek().messageOwner.date > newest.found.peek().messageOwner.date) {
                    newest = source;
                }
            }
            if (waiting) {
                return;
            }
            if (newest == null) {
                break;
            }
            results.add(newest.found.poll());
        }
        loading = false;
        int count = results.size();
        for (int i = 0; i < sources.size(); i++) {
            count += sources.get(i).found.size() + sources.get(i).notLoadedCount;
        }
        final boolean added = results.size() > shown;
        final int position = firstPage ? 0 : jumpToMessage && added ? shown : getMediaDataController().getSearchPosition();
        final boolean jump = jumpToMessage && (firstPage || added);
        firstPage = false;
        getMediaDataController().setFeedSearchResults(classGuid, query, results, position, count, isEnded(), jump);
    }

    private void request(Source source) {
        final int requestGeneration = generation;
        final String requestQuery = query;
        final boolean isHashtag = requestQuery.trim().startsWith("#") || requestQuery.trim().startsWith("$");
        final FeedController feed = FeedController.getInstance(currentAccount);
        final TLMethod_messages_search req = new TLMethod_messages_search();
        req.peer = getMessagesController().getInputPeer(source.dialogId);
        req.q = requestQuery;
        req.filter = new TLGen_MessagesFilter_inputMessagesFilterEmpty();
        req.limit = PAGE;
        req.offset_id = source.offsetId;
        req.min_id = feed.getBoundary(source.dialogId);
        source.requestId = getConnectionsManager().sendRequest(req, (response, error) -> {
            final ArrayList<MessageObject> loaded = new ArrayList<>();
            if (response instanceof TLGen_messages_Messages) {
                final TLGen_messages_Messages res = (TLGen_messages_Messages) response;
                for (int i = 0; i < res.messages.size(); i++) {
                    final MessageObject messageObject = new MessageObject(currentAccount, res.messages.get(i), null, null, null, null, null, true, true, 0, false, false, false);
                    if (messageObject.hasValidGroupId()) {
                        messageObject.isPrimaryGroupMessage = true;
                    }
                    messageObject.setQuery(requestQuery, !isHashtag);
                    loaded.add(messageObject);
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (requestGeneration != generation) {
                    return;
                }
                source.requestId = 0;
                source.ended = true;
                if (response instanceof TLGen_messages_Messages) {
                    final TLGen_messages_Messages res = (TLGen_messages_Messages) response;
                    getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);
                    getMessagesController().putUsers(res.users, false);
                    getMessagesController().putChats(res.chats, false);
                    final int before = source.offsetId == 0 ? res.count : source.notLoadedCount;
                    for (int i = 0; i < loaded.size(); i++) {
                        final MessageObject messageObject = loaded.get(i);
                        source.offsetId = source.offsetId == 0 ? messageObject.getId() : Math.min(source.offsetId, messageObject.getId());
                        if (!(messageObject.messageOwner instanceof TLRPC.TL_messageService) && feed.isPostVisible(folderId, source.dialogId, messageObject.getId()) && !feed.isPostFiltered(folderId, messageObject)) {
                            source.found.add(messageObject);
                        }
                    }
                    source.ended = loaded.size() < PAGE;
                    source.notLoadedCount = source.ended ? 0 : Math.max(0, before - loaded.size());
                } else {
                    source.notLoadedCount = 0;
                }
                pump();
            });
        });
        getConnectionsManager().bindRequestToGuid(source.requestId, classGuid);
    }
}
