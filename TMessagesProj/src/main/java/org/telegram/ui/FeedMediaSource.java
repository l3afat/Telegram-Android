package org.telegram.ui;

import org.telegram.tlgen.*;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Stories.StoriesController;

import java.util.ArrayList;

/** What {@link org.telegram.ui.Components.SharedMediaLayout} shows for a theme of the feed, where a profile shows the media of its only chat. */
public interface FeedMediaSource {

    /**
     * The next page of the media, new ones first. The answer always comes later, not from this call.
     * @param type MEDIA_* of {@link org.telegram.messenger.MediaDataController}
     */
    void load(int type, Utilities.Callback2<ArrayList<MessageObject>, Boolean> onLoaded);

    /** The next {@link #load} starts from the newest again. */
    void reset(int type);

    /** The next {@link #load} starts from this day of the calendar. */
    void jump(int type, int day);

    /** After {@link #jump}: the media that are newer than all the loaded ones, new ones first, and whether they are the newest. */
    void loadNewer(int type, Utilities.Callback2<ArrayList<MessageObject>, Boolean> onLoaded);

    /** The answer always comes later, not from this call. */
    void loadCalendar(int type, Utilities.Callback<FeedMediaCalendar> onLoaded);

    /** All the media are loaded, so their number is known exactly. */
    void setMediaCount(int type, int count);

    void search(int type, String query, Utilities.Callback<ArrayList<MessageObject>> onFound);

    /** Whether the theme shows this new post; prepares it for the lists. */
    boolean accepts(MessageObject messageObject);

    StoriesController.StoriesList getStories();

    /** The tab of the similar channels is opened. */
    void loadSimilarChannels();

    ArrayList<TLGen_Chat> getSimilarChannels();

    boolean isLoadingSimilarChannels();

    /** The tabs, in the order of the user. */
    ArrayList<Integer> getTabs();

    void setTabs(ArrayList<Integer> tabs);
}
