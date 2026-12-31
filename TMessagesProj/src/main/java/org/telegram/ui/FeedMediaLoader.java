package org.telegram.ui;

import org.telegram.tlgen.*;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BaseController;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLMethod;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;

/**
 * The media, files, links and so on of the posts of a feed's theme, new ones first: only what the theme itself shows.
 * A few channels are asked one by one; for many the server searches in all the channels of the user at once, and the
 * posts of the theme are taken out of what it finds.
 */
public class FeedMediaLoader extends BaseController {

    private static final int MAX_CHANNELS = 20;
    private static final int MAX_PROBED_CHANNELS = 3;
    private static final int MAX_PROBED_PAGES = 5;
    private static final int MAX_REQUESTS = 8;
    private static final int CHANNEL_PAGE = 50;
    private static final int GLOBAL_PAGE = 100;
    /** 25.12.2026, the first version with the feed: there are no older posts in it. */
    static final int FEED_START_DATE = 1798138800;

    public interface OnLoaded {
        void onLoaded(ArrayList<TLRPC.Message> messages, boolean ended);
    }

    private static class Source {
        /** 0: all the channels of the user */
        final long dialogId;
        final ArrayDeque<TLRPC.Message> found = new ArrayDeque<>();
        int offsetId;
        int offsetRate;
        long offsetDialogId;
        int requestId;
        boolean ended;

        Source(long dialogId) {
            this.dialogId = dialogId;
        }
    }

    private final int folderId;
    private final TLGen_MessagesFilter filter;
    private final String query;
    private final int minDate;
    private final int maxDate;
    private final int classGuid = ConnectionsManager.generateClassGuid();
    private final ArrayList<Source> sources = new ArrayList<>();
    private final HashSet<Long> channels = new HashSet<>();
    private final ArrayList<TLRPC.Message> page = new ArrayList<>();
    private boolean started;
    private boolean probe;
    private int pages;
    private boolean uncertain;
    private boolean destroyed;
    private int target;
    private OnLoaded callback;

    /** @param query what to search for in them, empty for all of them */
    public FeedMediaLoader(int account, int folderId, TLGen_MessagesFilter filter, String query) {
        this(account, folderId, filter, query, 0, 0);
    }

    /** @param maxDate both dates are included, 0: without this limit */
    public FeedMediaLoader(int account, int folderId, TLGen_MessagesFilter filter, String query, int minDate, int maxDate) {
        super(account);
        this.minDate = minDate;
        this.maxDate = maxDate;
        this.folderId = folderId;
        this.filter = filter;
        this.query = query;
    }

    /** Only finds out whether there is anything at all: with as few requests as possible. */
    public void probe(Utilities.Callback2<Boolean, Boolean> onFound) {
        probe = true;
        load(1, (messages, ended) -> onFound.run(!messages.isEmpty(), !uncertain));
    }

    public void load(int count, OnLoaded onLoaded) {
        if (destroyed) {
            return;
        }
        if (!started) {
            started = true;
            start();
        }
        callback = onLoaded;
        target = count;
        pump();
    }

    public void destroy() {
        destroyed = true;
        callback = null;
        getConnectionsManager().cancelRequestsForGuid(classGuid);
    }

    private void start() {
        final FeedController feed = FeedController.getInstance(currentAccount);
        if (folderId == FeedRecommendations.FOLDER_ID) {
            // all the posts of this theme are on the device
            final Source source = new Source(0);
            source.ended = true;
            final ArrayList<TLRPC.Message> messages = new ArrayList<>();
            for (TLRPC.Message message : feed.getRecommendations().getMessages()) {
                if (matches(message) && isFound(message)) {
                    messages.add(message);
                }
            }
            Collections.sort(messages, (a, b) -> Integer.compare(b.date, a.date)); // they are in the order in which they were chosen
            addVisible(source, messages);
            sources.add(source);
            return;
        }
        for (long dialogId : feed.getChannels(folderId)) {
            if (feed.getTopMessageId(dialogId) > feed.getBoundary(dialogId) || feed.getTopMessageId(dialogId) <= 0) {
                channels.add(dialogId);
            }
        }
        if (channels.size() > (probe ? MAX_PROBED_CHANNELS : MAX_CHANNELS)) {
            sources.add(new Source(0));
        } else {
            for (long dialogId : channels) {
                sources.add(new Source(dialogId));
            }
        }
    }

    /** Only for the posts that are on the device, the server searches itself. */
    private boolean isFound(TLRPC.Message message) {
        final String words = query.trim();
        if (words.isEmpty()) {
            return true;
        }
        final StringBuilder text = new StringBuilder();
        if (message.message != null) {
            text.append(message.message);
        }
        final TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media != null && media.document != null) {
            text.append(' ').append(FileLoader.getDocumentFileName(media.document));
            for (int i = 0; i < media.document.attributes.size(); i++) {
                final TLRPC.DocumentAttribute attribute = media.document.attributes.get(i);
                if (attribute instanceof TLRPC.TL_documentAttributeAudio) {
                    text.append(' ').append(attribute.title).append(' ').append(attribute.performer);
                }
            }
        }
        final String normalized = FeedFilters.normalizeText(text.toString());
        for (String word : FeedFilters.normalizeText(words).trim().split("\\s+")) {
            if (!normalized.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVideo(TLRPC.Message message) {
        return MessageObject.isVideoMessage(message) && !MessageObject.isRoundVideoMessage(message);
    }

    private boolean matches(TLRPC.Message message) {
        if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterUrl) {
            for (int i = 0; i < message.entities.size(); i++) {
                final TLRPC.MessageEntity entity = message.entities.get(i);
                if (entity instanceof TLRPC.TL_messageEntityUrl || entity instanceof TLRPC.TL_messageEntityTextUrl || entity instanceof TLRPC.TL_messageEntityEmail) {
                    return true;
                }
            }
            return false;
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotoVideo) {
            return MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaPhoto || isVideo(message);
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterPhotos) {
            return MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaPhoto;
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterVideo) {
            return isVideo(message);
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterGif) {
            return isGif(message);
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterMusic) {
            return MessageObject.isMusicMessage(message);
        } else if (filter instanceof TLGen_MessagesFilter_inputMessagesFilterRoundVoice) {
            return MessageObject.isVoiceMessage(message) || MessageObject.isRoundVideoMessage(message);
        }
        return MessageObject.getMedia(message) instanceof TLRPC.TL_messageMediaDocument && !isGif(message) && !MessageObject.isVideoMessage(message) && !MessageObject.isRoundVideoMessage(message) &&
            !MessageObject.isMusicMessage(message) && !MessageObject.isVoiceMessage(message) && !MessageObject.isStickerMessage(message) && !MessageObject.isAnimatedStickerMessage(message);
    }

    private static boolean isGif(TLRPC.Message message) {
        final TLRPC.MessageMedia media = MessageObject.getMedia(message);
        return media != null && MessageObject.isGifDocument(media.document);
    }

    /** Takes the newest post of all the sources until a page is full; it needs at least one post of every source. */
    private void pump() {
        while (page.size() < target) {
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
                } else if (newest == null || source.found.peek().date > newest.found.peek().date) {
                    newest = source;
                }
            }
            if (waiting) {
                return;
            }
            if (newest == null) {
                break;
            }
            page.add(newest.found.poll());
        }
        boolean ended = true;
        for (int i = 0; i < sources.size(); i++) {
            ended &= sources.get(i).ended && sources.get(i).found.isEmpty();
        }
        final ArrayList<TLRPC.Message> result = new ArrayList<>(page);
        page.clear();
        final OnLoaded onLoaded = callback;
        callback = null;
        if (onLoaded != null) {
            onLoaded.onLoaded(result, ended);
        }
    }

    private void request(Source source) {
        final FeedController feed = FeedController.getInstance(currentAccount);
        final int limit = source.dialogId == 0 ? GLOBAL_PAGE : CHANNEL_PAGE;
        final TLMethod<?> request;
        if (source.dialogId == 0) {
            final TLMethod_messages_searchGlobal req = new TLMethod_messages_searchGlobal();
            req.broadcasts_only = true;
            req.q = query;
            req.filter = filter;
            req.min_date = Math.max(FEED_START_DATE, minDate - 1);
            if (maxDate != 0) {
                req.max_date = maxDate + 1;
            }
            req.offset_rate = source.offsetRate;
            req.offset_id = source.offsetId;
            req.offset_peer = source.offsetDialogId == 0 ? new TLGen_InputPeer_inputPeerEmpty() : getMessagesController().getInputPeer(source.offsetDialogId);
            req.limit = limit;
            request = req;
        } else {
            final TLMethod_messages_search req = new TLMethod_messages_search();
            req.peer = getMessagesController().getInputPeer(source.dialogId);
            req.q = query;
            req.filter = filter;
            req.limit = limit;
            req.offset_id = source.offsetId;
            req.min_id = feed.getBoundary(source.dialogId);
            if (minDate != 0) {
                req.min_date = minDate - 1;
            }
            if (maxDate != 0) {
                req.max_date = maxDate + 1;
            }
            request = req;
        }
        source.requestId = getConnectionsManager().sendRequest(request, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (destroyed) {
                return;
            }
            source.requestId = 0;
            source.ended = true;
            if (response instanceof TLGen_messages_Messages) {
                final TLGen_messages_Messages res = (TLGen_messages_Messages) response;
                getMessagesStorage().putUsersAndChats(res.users, res.chats, true, true);
                getMessagesController().putUsers(res.users, false);
                getMessagesController().putChats(res.chats, false);
                if (!res.messages.isEmpty()) {
                    final TLRPC.Message last = res.messages.get(res.messages.size() - 1);
                    if (source.dialogId == 0) {
                        final boolean moved = last.id != source.offsetId || MessageObject.getDialogId(last) != source.offsetDialogId;
                        source.offsetDialogId = MessageObject.getDialogId(last);
                        source.offsetRate = res.next_rate;
                        source.ended = !moved || res.next_rate == 0;
                    } else {
                        // the server may give a bit less than a page before the end
                        source.ended = res.messages.size() < limit / 2 || last.id == source.offsetId;
                    }
                    source.offsetId = last.id;
                }
                addVisible(source, res.messages);
                if (probe && source.found.isEmpty() && !source.ended && ++pages >= MAX_PROBED_PAGES) {
                    source.ended = true;
                    uncertain = true;
                }
            } else {
                uncertain = true;
            }
            pump();
        }));
        getConnectionsManager().bindRequestToGuid(source.requestId, classGuid);
    }

    private void addVisible(Source source, ArrayList<TLRPC.Message> messages) {
        final FeedController feed = FeedController.getInstance(currentAccount);
        final ArrayList<MessageObject> visible = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            final TLRPC.Message message = messages.get(i);
            final long dialogId = MessageObject.getDialogId(message);
            if (message instanceof TLRPC.TL_messageService || message instanceof TLRPC.TL_messageEmpty || !feed.isPostVisible(folderId, dialogId, message.id)) {
                continue;
            }
            if (minDate != 0 && message.date < minDate || maxDate != 0 && message.date > maxDate) {
                continue;
            }
            if (folderId != FeedRecommendations.FOLDER_ID && !channels.contains(dialogId)) {
                continue;
            }
            final MessageObject messageObject = new MessageObject(currentAccount, message, false, false);
            feed.isPostFiltered(folderId, messageObject); // the text of an album is on one of its parts
            visible.add(messageObject);
        }
        for (int i = 0; i < visible.size(); i++) {
            if (!feed.isPostFiltered(folderId, visible.get(i))) {
                source.found.add(visible.get(i).messageOwner);
            }
        }
    }
}
