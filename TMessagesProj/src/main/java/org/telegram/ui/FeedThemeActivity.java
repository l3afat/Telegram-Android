package org.telegram.ui;

import org.telegram.tlgen.*;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;

import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.SharedMediaLayout;
import org.telegram.ui.Stories.StoriesController;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;

/**
 * The page of a feed's theme: the profile of a channel, {@link ProfileActivity}, for a made-up channel with the name and
 * the photo of the theme. Only the figures, the buttons and the source of the media are its own.
 */
public class FeedThemeActivity extends ProfileActivity implements FeedMediaSource {

    private static final int ITEM_SHORTCUT = 2001;
    private static final int ITEM_READ = 2002;
    private static final int ITEM_HIDE = 2003;
    private static final int ITEM_SHOW = 2004;
    private static final int ITEM_DELETE = 2005;

    private static final int MEDIA_PAGE = 50;
    private static final int SIMILAR_REQUESTS = 4;
    private static final int SIMILAR_TIMEOUT = 10_000;
    private static final int MAX_SIMILAR_CHANNELS = 100;

    private final int themeId;
    private MessagesController.DialogFilter theme;

    private final HashMap<Integer, FeedMediaLoader> loaders = new HashMap<>();
    private final HashMap<Integer, FeedMediaLoader> newerLoaders = new HashMap<>();
    private final HashMap<Integer, FeedMediaCalendar> calendars = new HashMap<>();
    /** After a jump to a date: the newest day of the calendar whose media are loaded. */
    private final HashMap<Integer, Integer> firstDays = new HashMap<>();
    private FeedMediaLoader searchLoader;
    /** The ids of posts of different channels can be the same, these are not. */
    private final HashMap<String, Integer> mediaKeys = new HashMap<>();
    /** By the types of the media, 0 while it is not known. */
    private final int[] mediaCounts = new int[11];

    private boolean outdated;
    private int recommendationsGeneration;

    public FeedThemeActivity(int themeId) {
        super(createArguments(themeId), createPreloader());
        this.themeId = themeId;
    }

    private static Bundle createArguments(int themeId) {
        final Bundle args = new Bundle();
        args.putLong("chat_id", FeedController.getThemeChatId(themeId));
        return args;
    }

    /** It loads nothing: there is no such chat on the server. */
    private static SharedMediaLayout.SharedMediaPreloader createPreloader() {
        final SharedMediaLayout.SharedMediaPreloader preloader = new SharedMediaLayout.SharedMediaPreloader(null);
        for (int type = 0; type <= MediaDataController.MEDIA_GIF; type++) {
            preloader.getLastMediaCount()[type] = 1; // not known, all the tabs are shown
        }
        return preloader;
    }

    private FeedController getController() {
        return FeedController.getInstance(currentAccount);
    }

    private boolean isRecommendations() {
        return themeId == FeedRecommendations.FOLDER_ID;
    }

    /** Only the recommendations can be hidden. */
    private boolean isHidden() {
        return getController().getFolder(themeId) == null;
    }

    /** They are being chosen, {@link NotificationCenter#feedRecommendationsUpdated} follows. */
    private boolean isWaitingForRecommendations() {
        return isRecommendations() && !isHidden() && !getController().getRecommendations().isReady();
    }

    private boolean updateTheme() {
        theme = null;
        for (MessagesController.DialogFilter folder : getController().getAllFolders()) {
            if (folder.id == themeId) {
                theme = folder;
            }
        }
        if (theme == null) {
            return false;
        }
        final long chatId = FeedController.getThemeChatId(themeId);
        TLGen_Chat chat = getMessagesController().getChat(chatId);
        if (chat == null) {
            chat = new TLGen_Chat_channel();
            chat.id = chatId;
            chat.access_hash = 1;
            chat.broadcast = true;
        }
        chat.title = theme.name;
        chat.photo = getController().getFolderChatPhoto(themeId);
        getMessagesController().putChat(chat, true);
        return true;
    }

    @Override
    public boolean onFragmentCreate() {
        if (!updateTheme() || !super.onFragmentCreate()) {
            return false;
        }
        if (isRecommendations() && !isHidden()) {
            getController().getRecommendations().open(this);
        }
        recommendationsGeneration = getController().getRecommendations().getGeneration();
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedRecommendationsUpdated);
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedRecommendationsUpdated);
        super.onFragmentDestroy();
        stopMedia();
        getController().getRecommendations().close(this);
    }

    private void stopMedia() {
        for (int type = 0; type <= MediaDataController.MEDIA_GIF; type++) {
            reset(type);
        }
        for (FeedMediaCalendar calendar : calendars.values()) {
            calendar.destroy();
        }
        calendars.clear();
        Arrays.fill(mediaCounts, 0);
        if (searchLoader != null) {
            searchLoader.destroy();
            searchLoader = null;
        }
        storiesGeneration++;
        stopProbes();
        stopSimilarChannels();
    }

    @Override
    public View createView(Context context) {
        stopMedia(); // of the previous view
        stories = new ThemeStoriesList(currentAccount, null);
        loadEmptyTabs();
        final View view = super.createView(context);
        loadStories();
        probeTabs();
        return view;
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.feedFoldersUpdated || id == NotificationCenter.feedFiltersUpdated || id == NotificationCenter.feedRecommendationsUpdated) {
            if (id == NotificationCenter.feedRecommendationsUpdated && (!isRecommendations() || recommendationsGeneration == getController().getRecommendations().getGeneration())) {
                return;
            }
            outdated = true;
            if (!isPaused) {
                checkOutdated();
            }
            return;
        }
        super.didReceivedNotification(id, account, args);
    }

    private void checkOutdated() {
        if (!outdated || fragmentView == null) {
            return;
        }
        outdated = false;
        if (!updateTheme()) {
            return;
        }
        recommendationsGeneration = getController().getRecommendations().getGeneration();
        updateHeader();
        stopMedia();
        stories = new ThemeStoriesList(currentAccount, null);
        loadEmptyTabs();
        sharedMediaLayout.onFeedTabsChanged();
        sharedMediaLayout.reloadFeed();
        loadStories();
        probeTabs();
        updateSelectedMediaTabText();
    }

    private void updateHeader() {
        updateProfileData(false);
        createActionBarMenu(false);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (fragmentView != null && updateTheme()) {
            updateHeader();
            checkOutdated();
        }
        if (similarRetryDelayed) {
            retrySimilarChannels();
        }
    }

    @Override
    public boolean needDelayOpenAnimation() {
        return false; // nothing comes from the server for the header
    }

    // what the profile shows

    @Override
    protected boolean isTheme() {
        return true;
    }

    @Override
    protected FeedMediaSource getThemeMedia() {
        return this;
    }

    @Override
    protected CharSequence getThemeName(SimpleTextView textView) {
        textView.setEmojiCacheType(theme.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
        final CharSequence name = Emoji.replaceEmoji(theme.name, textView.getPaint().getFontMetricsInt(), false);
        return MessageObject.replaceAnimatedEmoji(name, theme.entities, textView.getPaint().getFontMetricsInt());
    }

    @Override
    protected CharSequence getThemeStatus() {
        final int count = isRecommendations() ? isHidden() ? 0 : getController().getRecommendations().getChannelsCount() : theme.alwaysShow.size();
        final ArrayList<String> parts = new ArrayList<>();
        if (getController().isMainFolder(themeId)) {
            parts.add(getString(R.string.FeedMainTheme));
        }
        if (count > 0 || !isRecommendations()) {
            parts.add(formatPluralString("Channels", count));
        }
        return TextUtils.join(" • ", parts);
    }

    @Override
    protected void setThemeAvatar(AvatarDrawable drawable) {
        FeedController.setFolderAvatar(drawable, themeId, theme.name);
    }

    @Override
    protected boolean canEditTheme() {
        return true;
    }

    @Override
    protected void editTheme() {
        FeedSettingsActivity.openThemeSettings(this, theme);
    }

    @Override
    protected void createThemeMenu(ActionBarMenuItem menu) {
        final boolean hidden = isHidden();
        if (!hidden && getController().getFolderUnreadCount(themeId) > 0) {
            menu.addSubItem(ITEM_READ, R.drawable.msg_markread, getString(R.string.MarkAllAsRead));
        }
        if (!hidden) {
            menu.addSubItem(ITEM_SHORTCUT, R.drawable.msg_home, getString(R.string.AddShortcut));
        }
        if (!isRecommendations()) {
            menu.addSubItem(ITEM_DELETE, R.drawable.msg_delete, getString(R.string.FeedThemeDelete))
                .setColorKeys(Theme.key_text_RedBold, Theme.key_text_RedRegular);
        } else if (hidden) {
            menu.addSubItem(ITEM_SHOW, R.drawable.msg_stories_views, getString(R.string.FeedThemeShow));
        } else {
            menu.addSubItem(ITEM_HIDE, R.drawable.msg_archive_hide, getString(R.string.FeedThemeHide));
        }
    }

    @Override
    protected boolean onThemeMenuClick(int id) {
        if (id == ITEM_SHORTCUT) {
            getController().installShortcut(theme);
        } else if (id == ITEM_READ) {
            getController().markFolderAsRead(themeId);
            createActionBarMenu(false);
        } else if (id == ITEM_HIDE) {
            getController().setRecommendationsEnabled(false);
            finishFragment();
        } else if (id == ITEM_SHOW) {
            getController().setRecommendationsEnabled(true);
            getController().getRecommendations().open(this);
        } else if (id == ITEM_DELETE) {
            FeedSettingsActivity.showDeleteAlert(this, theme, this::finishFragment);
        } else {
            return false;
        }
        return true;
    }

    @Override
    protected int[] getMediaCounts() {
        return mediaCounts;
    }

    @Override
    public void updateSelectedMediaTabText() {
        if (similarRetryDelayed) {
            AndroidUtilities.runOnUIThread(similarRetry); // the tab may be open now
        }
        if (sharedMediaLayout != null && sharedMediaLayout.getClosestTab() == SharedMediaLayout.TAB_RECOMMENDED_CHANNELS) {
            setMediaCounterText(similarChannels == null || similarChannels.isEmpty() && similarLoading ? getString(R.string.SimilarChannelsTab) : formatPluralString("Channels", similarChannels.size()));
        } else {
            super.updateSelectedMediaTabText();
        }
    }

    // the media

    private static TLGen_MessagesFilter getFilter(int type) {
        switch (type) {
            case MediaDataController.MEDIA_FILE:
                return new TLGen_MessagesFilter_inputMessagesFilterDocument();
            case MediaDataController.MEDIA_AUDIO:
                return new TLGen_MessagesFilter_inputMessagesFilterRoundVoice();
            case MediaDataController.MEDIA_URL:
                return new TLGen_MessagesFilter_inputMessagesFilterUrl();
            case MediaDataController.MEDIA_MUSIC:
                return new TLGen_MessagesFilter_inputMessagesFilterMusic();
            case MediaDataController.MEDIA_GIF:
                return new TLGen_MessagesFilter_inputMessagesFilterGif();
            case MediaDataController.MEDIA_PHOTOS_ONLY:
                return new TLGen_MessagesFilter_inputMessagesFilterPhotos();
            case MediaDataController.MEDIA_VIDEOS_ONLY:
                return new TLGen_MessagesFilter_inputMessagesFilterVideo();
            default:
                return new TLGen_MessagesFilter_inputMessagesFilterPhotoVideo();
        }
    }

    private void setKey(MessageObject messageObject) {
        final String id = messageObject.getDialogId() + "_" + messageObject.getId();
        Integer key = mediaKeys.get(id);
        if (key == null) {
            mediaKeys.put(id, key = mediaKeys.size() + 1);
        }
        messageObject.feedMediaKey = key;
    }

    /** The answer always comes later: the lists do not expect it at once. */
    private void createMessages(ArrayList<TLRPC.Message> messages, Utilities.Callback<ArrayList<MessageObject>> onCreated) {
        Utilities.searchQueue.postRunnable(() -> {
            final ArrayList<MessageObject> result = new ArrayList<>();
            for (int i = 0; i < messages.size(); i++) {
                final MessageObject messageObject = new MessageObject(currentAccount, messages.get(i), true, false);
                messageObject.createStrippedThumb();
                result.add(messageObject);
            }
            getFileLoader().checkMediaExistance(result);
            AndroidUtilities.runOnUIThread(() -> {
                for (int i = 0; i < result.size(); i++) {
                    setKey(result.get(i));
                }
                onCreated.run(result);
            });
        });
    }

    @Override
    public void load(int type, Utilities.Callback2<ArrayList<MessageObject>, Boolean> onLoaded) {
        if (isWaitingForRecommendations()) {
            return; // all the media are loaded again when they are there
        }
        if (isHidden()) {
            AndroidUtilities.runOnUIThread(() -> onLoaded.run(new ArrayList<>(), true));
            return;
        }
        FeedMediaLoader loader = loaders.get(type);
        if (loader == null) {
            final Integer firstDay = firstDays.get(type);
            final int maxDate = firstDay == null || firstDay == 0 ? 0 : calendars.get(type).days.get(firstDay).getEndDate();
            loaders.put(type, loader = new FeedMediaLoader(currentAccount, themeId, getFilter(type), "", 0, maxDate));
        }
        final FeedMediaLoader current = loader;
        loader.load(MEDIA_PAGE, (messages, ended) -> createMessages(messages, result -> {
            if (loaders.get(type) == current) {
                onLoaded.run(result, ended);
            }
        }));
    }

    @Override
    public void reset(int type) {
        dropLoader(type);
        if (type == MediaDataController.MEDIA_PHOTOVIDEO) {
            dropLoader(MediaDataController.MEDIA_PHOTOS_ONLY);
            dropLoader(MediaDataController.MEDIA_VIDEOS_ONLY);
        }
    }

    private void dropLoader(int type) {
        firstDays.remove(type);
        final FeedMediaLoader loader = loaders.remove(type);
        if (loader != null) {
            loader.destroy();
        }
        final FeedMediaLoader newerLoader = newerLoaders.remove(type);
        if (newerLoader != null) {
            newerLoader.destroy();
        }
    }

    @Override
    public void jump(int type, int day) {
        dropLoader(type);
        firstDays.put(type, day);
    }

    @Override
    public void loadNewer(int type, Utilities.Callback2<ArrayList<MessageObject>, Boolean> onLoaded) {
        final FeedMediaCalendar calendar = calendars.get(type);
        final Integer firstDay = firstDays.get(type);
        if (calendar == null || firstDay == null || firstDay == 0) {
            AndroidUtilities.runOnUIThread(() -> onLoaded.run(new ArrayList<>(), true));
            return;
        }
        // whole days, about a page of posts
        int day = firstDay - 1;
        int count = calendar.days.get(day).count;
        while (day > 0 && count < MEDIA_PAGE) {
            count += calendar.days.get(--day).count;
        }
        final int newestDay = day;
        final int minDate = calendar.days.get(firstDay).getEndDate() + 1;
        final int maxDate = newestDay == 0 ? 0 : calendar.days.get(newestDay).getEndDate();
        final FeedMediaLoader loader = new FeedMediaLoader(currentAccount, themeId, getFilter(type), "", minDate, maxDate);
        newerLoaders.put(type, loader);
        loader.load(Integer.MAX_VALUE, (messages, ended) -> createMessages(messages, result -> {
            if (newerLoaders.get(type) != loader) {
                return;
            }
            newerLoaders.remove(type);
            firstDays.put(type, newestDay);
            if (result.isEmpty() && newestDay > 0) {
                loadNewer(type, onLoaded);
            } else {
                onLoaded.run(result, newestDay == 0);
            }
        }));
    }

    @Override
    public void loadCalendar(int type, Utilities.Callback<FeedMediaCalendar> onLoaded) {
        if (isWaitingForRecommendations()) {
            return; // as the media
        }
        loadCalendar(type, isHidden() ? new ArrayList<>() : getController().getChannels(themeId), calendar -> {
            if (type == MediaDataController.MEDIA_PHOTOVIDEO && calendar.total > 0) {
                // their counters are separate
                loadCalendar(MediaDataController.MEDIA_PHOTOS_ONLY, calendar.channels, photos -> {
                    setMediaCount(MediaDataController.MEDIA_VIDEOS_ONLY, Math.max(0, calendar.total - photos.total));
                    updateSelectedMediaTabText();
                });
            }
            onLoaded.run(calendar);
        });
    }

    private void loadCalendar(int type, ArrayList<Long> channels, Utilities.Callback<FeedMediaCalendar> onLoaded) {
        FeedMediaCalendar calendar = calendars.get(type);
        if (calendar == null) {
            calendars.put(type, calendar = new FeedMediaCalendar(currentAccount, themeId, getFilter(type)));
        }
        final FeedMediaCalendar current = calendar;
        final boolean counted = calendar.loaded;
        calendar.load(channels, () -> {
            if (!counted) {
                mediaCounts[type] = current.total;
            }
            onLoaded.run(current);
        });
    }

    @Override
    public void setMediaCount(int type, int count) {
        mediaCounts[type] = count;
    }

    @Override
    public void search(int type, String query, Utilities.Callback<ArrayList<MessageObject>> onFound) {
        if (searchLoader != null) {
            searchLoader.destroy();
            searchLoader = null;
        }
        if (isHidden() || isWaitingForRecommendations()) {
            AndroidUtilities.runOnUIThread(() -> onFound.run(new ArrayList<>()));
            return;
        }
        final FeedMediaLoader loader = searchLoader = new FeedMediaLoader(currentAccount, themeId, getFilter(type), query);
        loader.load(MEDIA_PAGE, (messages, ended) -> createMessages(messages, result -> {
            if (searchLoader == loader) {
                onFound.run(result);
            }
        }));
    }

    @Override
    public boolean accepts(MessageObject messageObject) {
        final long dialogId = messageObject.getDialogId();
        // the recommendations are changed only all at once
        if (isRecommendations() || !getController().getChannels(themeId).contains(dialogId) || !getController().isPostVisible(themeId, dialogId, messageObject.getId()) || getController().isPostFiltered(themeId, messageObject)) {
            return false;
        }
        setKey(messageObject);
        return true;
    }

    // the tabs: the empty ones are not shown

    private HashSet<Integer> emptyTabs = new HashSet<>();
    /** Of the tab with this type of media, while it is not known whether there are any. */
    private final HashMap<Integer, FeedMediaLoader> probes = new HashMap<>();

    @Override
    public ArrayList<Integer> getTabs() {
        final ArrayList<Integer> tabs = getController().getMediaTabs(themeId);
        tabs.removeAll(emptyTabs);
        if (tabs.isEmpty()) {
            tabs.add(isRecommendations() ? SharedMediaLayout.TAB_RECOMMENDED_CHANNELS : SharedMediaLayout.TAB_PHOTOVIDEO); // it says that there is nothing
        }
        return tabs;
    }

    @Override
    public void setTabs(ArrayList<Integer> tabs) {
        getController().setMediaTabs(themeId, tabs);
    }

    /** As they were the last time, until it is known. */
    private void loadEmptyTabs() {
        final HashSet<Integer> known = getController().getEmptyTabs(themeId);
        emptyTabs = known != null ? known : new HashSet<>();
        if (getController().hasNoSimilarChannels(themeId) || getController().getChannels(themeId).isEmpty() && !isWaitingForRecommendations()) {
            emptyTabs.add(SharedMediaLayout.TAB_RECOMMENDED_CHANNELS);
        } else {
            emptyTabs.remove(SharedMediaLayout.TAB_RECOMMENDED_CHANNELS);
        }
    }

    private void stopProbes() {
        for (FeedMediaLoader probe : probes.values()) {
            probe.destroy();
        }
        probes.clear();
    }

    private void probeTabs() {
        stopProbes();
        if (isWaitingForRecommendations() || isHidden()) {
            return;
        }
        final ArrayList<Integer> types = new ArrayList<>();
        for (int tab : getController().getMediaTabs(themeId)) {
            if (tab != SharedMediaLayout.TAB_STORIES && tab != SharedMediaLayout.TAB_RECOMMENDED_CHANNELS) {
                types.add(tab); // the same number as of its media
                probes.put(tab, new FeedMediaLoader(currentAccount, themeId, getFilter(tab), ""));
            }
        }
        final HashSet<Integer> empty = new HashSet<>();
        final HashSet<Integer> found = new HashSet<>();
        for (int type : types) {
            final FeedMediaLoader probe = probes.get(type);
            // later: the recommendations answer at once
            AndroidUtilities.runOnUIThread(() -> {
                if (probes.get(type) != probe) {
                    return;
                }
                probe.probe((hasMedia, known) -> {
                    if (probes.get(type) != probe) {
                        return;
                    }
                    probes.remove(type);
                    if (hasMedia) {
                        found.add(type);
                    } else if (known) {
                        empty.add(type);
                    }
                    if (probes.isEmpty()) {
                        updateEmptyTabs(empty, found); // all at once
                    }
                });
            });
        }
    }

    private void updateEmptyTabs(HashSet<Integer> empty, HashSet<Integer> found) {
        final HashSet<Integer> was = new HashSet<>(emptyTabs);
        emptyTabs.addAll(empty);
        emptyTabs.removeAll(found);
        if (was.equals(emptyTabs) && getController().getEmptyTabs(themeId) != null) {
            return;
        }
        getController().setEmptyTabs(themeId, emptyTabs);
        if (sharedMediaLayout != null && !was.equals(emptyTabs)) {
            sharedMediaLayout.onFeedTabsChanged();
        }
    }

    private static HashSet<Integer> setOf(boolean filled, int tab) {
        final HashSet<Integer> result = new HashSet<>();
        if (filled) {
            result.add(tab);
        }
        return result;
    }

    // similar channels: of all the channels of the theme, those that are similar to several of them come first

    /** After an error the request is repeated after these pauses, or later if Telegram asks to wait. An empty answer is an answer. */
    private static final int[] SIMILAR_PAUSES = {5, 30, 120};

    private final ArrayDeque<Long> similarQueue = new ArrayDeque<>();
    /** To the ids of their requests. */
    private final HashMap<Long, Integer> similarRequested = new HashMap<>();
    private final HashMap<Long, Float> similarScores = new HashMap<>();
    private final ArrayList<Long> similarFailed = new ArrayList<>();
    @Nullable
    private ArrayList<TLGen_Chat> similarChannels;
    private boolean similarLoading;
    private int similarRetries;
    /** Seconds that Telegram has asked to wait. */
    private int similarWait;
    /** The time to repeat has come while the tab was not open. */
    private boolean similarRetryDelayed;
    private int similarGeneration;
    private final Runnable similarTimeout = this::onSimilarTimeout;
    private final Runnable similarRetry = this::retrySimilarChannels;

    private void stopSimilarChannels() {
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        AndroidUtilities.cancelRunOnUIThread(similarRetry);
        cancelSimilarRequests();
        similarGeneration++;
        similarQueue.clear();
        similarScores.clear();
        similarFailed.clear();
        similarChannels = null;
        similarLoading = false;
        similarRetries = 0;
        similarWait = 0;
        similarRetryDelayed = false;
    }

    private void cancelSimilarRequests() {
        for (int requestId : similarRequested.values()) {
            getConnectionsManager().cancelRequest(requestId, true);
        }
        similarRequested.clear();
    }

    private boolean isSimilarTabOpen() {
        return !isPaused && sharedMediaLayout != null && sharedMediaLayout.getClosestTab() == SharedMediaLayout.TAB_RECOMMENDED_CHANNELS;
    }

    @Override
    public void loadSimilarChannels() {
        if (similarLoading || similarChannels != null || isWaitingForRecommendations()) {
            return;
        }
        similarLoading = true;
        if (!isHidden()) {
            similarQueue.addAll(getController().getChannels(themeId));
        }
        final int generation = similarGeneration;
        AndroidUtilities.runOnUIThread(() -> {
            if (generation == similarGeneration) {
                requestSimilarChannels();
            }
        });
    }

    private void retrySimilarChannels() {
        AndroidUtilities.cancelRunOnUIThread(similarRetry);
        if (!similarLoading || similarFailed.isEmpty()) {
            return;
        }
        similarRetryDelayed = !isSimilarTabOpen();
        if (similarRetryDelayed) {
            return;
        }
        similarRetries++;
        similarWait = 0;
        similarQueue.addAll(similarFailed);
        similarFailed.clear();
        requestSimilarChannels();
    }

    private void requestSimilarChannels() {
        while (similarRequested.size() < SIMILAR_REQUESTS && !similarQueue.isEmpty()) {
            final long dialogId = similarQueue.poll();
            final MessagesController.ChannelRecommendations found = getMessagesController().getCachedChannelRecommendations(dialogId);
            if (found != null && found.wasPremium == getUserConfig().isPremium()) {
                addSimilarChannels(found);
            } else {
                requestSimilarChannels(dialogId);
            }
        }
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        if (similarRequested.isEmpty()) {
            finishSimilarChannels();
        } else {
            AndroidUtilities.runOnUIThread(similarTimeout, SIMILAR_TIMEOUT);
        }
    }

    private void requestSimilarChannels(long dialogId) {
        final TLMethod_channels_getChannelRecommendations req = new TLMethod_channels_getChannelRecommendations();
        req.channel = getMessagesController().getInputChannel(-dialogId);
        final int generation = similarGeneration;
        final int requestId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (generation != similarGeneration || similarRequested.remove(dialogId) == null) {
                return;
            }
            if (response instanceof TLGen_messages_Chats) {
                addSimilarChannels(getMessagesController().cacheChannelRecommendations(dialogId, (TLGen_messages_Chats) response));
            } else {
                similarFailed.add(dialogId);
                if (error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                    // nothing more is sent until then
                    similarWait = Math.max(similarWait, Utilities.parseInt(error.text));
                    similarFailed.addAll(similarQueue);
                    similarQueue.clear();
                }
            }
            requestSimilarChannels();
        }), ConnectionsManager.RequestFlagFailOnServerErrors | ConnectionsManager.RequestFlagDoNotWaitFloodWait);
        similarRequested.put(dialogId, requestId);
    }

    private void onSimilarTimeout() {
        final ArrayList<Long> silent = new ArrayList<>(similarRequested.keySet());
        cancelSimilarRequests();
        similarFailed.addAll(silent);
        similarFailed.addAll(similarQueue); // most likely there is no connection
        similarQueue.clear();
        finishSimilarChannels();
    }

    private void addSimilarChannels(MessagesController.ChannelRecommendations found) {
        for (int i = 0; i < found.chats.size(); i++) {
            final TLObject chat = found.chats.get(i);
            if (chat instanceof TLGen_Chat) {
                final long id = ((TLGen_Chat) chat).id;
                final Float score = similarScores.get(id);
                similarScores.put(id, (score != null ? score : 0) + 1f + 0.01f * (found.chats.size() - i) / found.chats.size());
            }
        }
    }

    /** All have answered, or have failed to: then what has come is shown until they are asked again. */
    private void finishSimilarChannels() {
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        final ArrayList<Long> channels = getController().getChannels(themeId);
        final ArrayList<TLGen_Chat> result = new ArrayList<>();
        for (long id : similarScores.keySet()) {
            final TLGen_Chat chat = getMessagesController().getChat(id);
            if (ChatObject.isChannelAndNotMegaGroup(chat) && ChatObject.isNotInChat(chat) && !channels.contains(-id)) {
                result.add(chat);
            }
        }
        Collections.sort(result, (a, b) -> {
            final int order = Float.compare(similarScores.get(b.id), similarScores.get(a.id));
            return order != 0 ? order : Long.compare(b.id, a.id);
        });
        similarChannels = new ArrayList<>(result.subList(0, Math.min(result.size(), MAX_SIMILAR_CHANNELS)));
        if (!similarFailed.isEmpty() && similarRetries < SIMILAR_PAUSES.length) {
            AndroidUtilities.cancelRunOnUIThread(similarRetry);
            AndroidUtilities.runOnUIThread(similarRetry, Math.max(SIMILAR_PAUSES[similarRetries], similarWait + 1) * 1000L);
        } else {
            similarLoading = false;
            if (similarFailed.isEmpty() && !channels.isEmpty() && !isHidden()) {
                // the open tab stays, it is hidden the next time
                getController().setNoSimilarChannels(themeId, similarChannels.isEmpty());
            }
        }
        if (sharedMediaLayout != null) {
            sharedMediaLayout.updateFeedSimilarChannels();
            updateSelectedMediaTabText();
        }
    }

    @Override
    public ArrayList<TLGen_Chat> getSimilarChannels() {
        return similarChannels != null ? similarChannels : new ArrayList<>();
    }

    @Override
    public boolean isLoadingSimilarChannels() {
        return similarLoading || isWaitingForRecommendations();
    }

    // the stories

    private StoriesController.StoriesList stories;
    private int storiesGeneration;
    private int storiesWaiting;

    @Override
    public StoriesController.StoriesList getStories() {
        return stories;
    }

    private void loadStories() {
        final int generation = ++storiesGeneration;
        if (isRecommendations()) {
            return; // without this tab
        }
        final ArrayList<TL_stories.StoryItem> found = new ArrayList<>();
        final ArrayList<Long> channels = new ArrayList<>();
        if (!isHidden()) {
            for (long dialogId : getController().getChannels(themeId)) {
                final TLGen_Chat chat = getMessagesController().getChat(-dialogId);
                if (chat != null && chat.stories_max_id != null && !chat.stories_unavailable) {
                    channels.add(dialogId);
                }
            }
        }
        storiesWaiting = channels.size();
        if (channels.isEmpty()) {
            showStories(found);
            return;
        }
        for (long dialogId : channels) {
            final TLMethod_stories_getPeerStories req = new TLMethod_stories_getPeerStories();
            req.peer = getMessagesController().getInputPeer(dialogId);
            final int requestId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (generation != storiesGeneration) {
                    return;
                }
                if (response instanceof TLGen_stories_PeerStories) {
                    final TLGen_stories_PeerStories res = (TLGen_stories_PeerStories) response;
                    getMessagesController().putUsers(res.users, false);
                    getMessagesController().putChats(res.chats, false);
                    final int now = getConnectionsManager().getCurrentTime();
                    for (TL_stories.StoryItem story : res.stories.stories) {
                        if (story instanceof TL_stories.TL_storyItem && story.expire_date > now && !(story.media instanceof TLRPC.TL_messageMediaVideoStream)) {
                            story.dialogId = dialogId;
                            found.add(story);
                        }
                    }
                }
                if (--storiesWaiting == 0) {
                    showStories(found);
                }
            }));
            getConnectionsManager().bindRequestToGuid(requestId, classGuid);
        }
    }

    private void showStories(ArrayList<TL_stories.StoryItem> found) {
        Collections.sort(found, (a, b) -> Integer.compare(b.date, a.date));
        stories = new ThemeStoriesList(currentAccount, found);
        if (sharedMediaLayout != null) {
            sharedMediaLayout.updateFeedStories();
            updateSelectedMediaTabText();
            updateEmptyTabs(setOf(found.isEmpty(), SharedMediaLayout.TAB_STORIES), setOf(!found.isEmpty(), SharedMediaLayout.TAB_STORIES));
        }
    }

    /** The active stories of the channels of the theme, new ones first. They can be from different channels, as the found ones. */
    private static class ThemeStoriesList extends StoriesController.SearchStoriesList {
        private final ArrayList<ArrayList<Integer>> days = new ArrayList<>();

        private final boolean waiting;

        /** @param stories null while they are not known yet */
        ThemeStoriesList(int currentAccount, @Nullable ArrayList<TL_stories.StoryItem> stories) {
            super(currentAccount, null, "");
            waiting = stories == null;
            if (waiting) {
                return;
            }
            for (TL_stories.StoryItem story : stories) {
                story.messageId = messageObjects.size() + 1; // 0 is no message
                final MessageObject message = new MessageObject(currentAccount, story);
                message.generateThumbs(false);
                final ArrayList<Integer> day = new ArrayList<>();
                day.add(story.messageId);
                days.add(day);
                messageObjects.add(message);
            }
        }

        @Override
        public boolean load(boolean force, int count, java.util.List<Integer> ids) {
            return false;
        }

        @Override
        public int getCount() {
            return messageObjects.size();
        }

        @Override
        protected ArrayList<ArrayList<Integer>> getDays() {
            return days;
        }

        @Override
        public boolean isLoading() {
            return waiting;
        }

        @Override
        public boolean isFull() {
            return !waiting;
        }
    }
}
