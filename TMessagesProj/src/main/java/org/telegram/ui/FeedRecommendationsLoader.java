package org.telegram.ui;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;

/** The posts of {@link FeedRecommendations} are already chosen and loaded, so the screen gets them all at once. */
public class FeedRecommendationsLoader extends FeedLoader {

    private final int currentAccount;
    private final Delegate delegate;
    private boolean destroyed;
    private int generation;

    public FeedRecommendationsLoader(int currentAccount, Delegate delegate) {
        super(currentAccount, FeedRecommendations.FOLDER_ID, new ArrayList<>(), delegate);
        this.currentAccount = currentAccount;
        this.delegate = delegate;
    }

    private interface Anchor {
        /** @param messages oldest first */
        MessageObject find(ArrayList<MessageObject> messages);
    }

    private static MessageObject findUnread(ArrayList<MessageObject> messages) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).isUnread()) {
                return messages.get(i);
            }
        }
        return null;
    }

    @Override
    public void destroy() {
        super.destroy();
        destroyed = true;
    }

    @Override
    public void loadFirstUnread(int count, int loadIndex) {
        load(loadIndex, FeedRecommendationsLoader::findUnread);
    }

    @Override
    public void loadEnd(int count, int loadIndex) {
        load(loadIndex, messages -> null);
    }

    @Override
    public void loadAround(long dialogId, int messageId, int count, int loadIndex) {
        load(loadIndex, messages -> {
            for (int i = 0; i < messages.size(); i++) {
                if (messages.get(i).getDialogId() == dialogId && messages.get(i).getId() == messageId) {
                    return messages.get(i);
                }
            }
            return findUnread(messages);
        });
    }

    @Override
    public void loadAtDate(int date, int count, int loadIndex) {
        load(loadIndex, messages -> {
            for (int i = 0; i < messages.size(); i++) {
                if (messages.get(i).messageOwner.date >= date) {
                    return messages.get(i);
                }
            }
            return null;
        });
    }

    @Override
    public void loadOlder(int count, int loadIndex) {
        AndroidUtilities.runOnUIThread(() -> loaded(LOAD_OLDER, loadIndex, new ArrayList<>(), null));
    }

    @Override
    public void loadNewer(int count, int loadIndex) {
        AndroidUtilities.runOnUIThread(() -> loaded(LOAD_NEWER, loadIndex, new ArrayList<>(), null));
    }

    private void loaded(int type, int loadIndex, ArrayList<MessageObject> messages, MessageObject anchor) {
        if (!destroyed) {
            delegate.onFeedLoaded(type, loadIndex, messages, anchor, true, true);
        }
    }

    private void load(int loadIndex, Anchor anchor) {
        final int loadGeneration = ++generation;
        final ArrayList<TLRPC.Message> source = FeedController.getInstance(currentAccount).getRecommendations().getMessages();
        Utilities.globalQueue.postRunnable(() -> {
            final ArrayList<MessageObject> messages = new ArrayList<>();
            for (int i = 0; i < source.size(); i++) {
                messages.add(new MessageObject(currentAccount, source.get(i), true, false));
            }
            FileLoader.getInstance(currentAccount).checkMediaExistance(messages);
            if (MessageObject.canCreateStripedThubms()) {
                for (int i = 0; i < messages.size(); i++) {
                    messages.get(i).createStrippedThumb();
                }
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (loadGeneration != generation) {
                    return; // the screen is already waiting for another load
                }
                findFilteredAlbums(messages);
                final ArrayList<MessageObject> posts = new ArrayList<>();
                for (int i = 0; i < messages.size(); i++) {
                    if (isPost(messages.get(i))) {
                        posts.add(messages.get(i));
                    }
                }
                final ArrayList<MessageObject> oldestFirst = new ArrayList<>(posts);
                Collections.reverse(oldestFirst);
                loaded(LOAD_AROUND, loadIndex, posts, anchor.find(oldestFirst));
            });
        });
    }
}
