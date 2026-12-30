package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.math.MathUtils;
import androidx.core.view.NestedScrollingParent3;
import androidx.core.view.NestedScrollingParentHelper;
import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stories;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.SimpleActionBarMenuItem;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SharedMediaLayout;
import org.telegram.ui.Components.blur3.ViewGroupPartRenderer;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.Stories.StoriesController;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;

import me.vkryl.android.animator.BoolAnimator;

/**
 * The page of a feed's theme, as the profile of a channel: its photo and name, and the media of the posts that the theme
 * shows, in the same {@link SharedMediaLayout} as the profiles have.
 */
public class FeedThemeActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate, SharedMediaLayout.Delegate, FeedMediaSource {

    private static final int ITEM_EDIT = 1;
    private static final int ITEM_OTHER = 2;
    private static final int ITEM_SHORTCUT = 3;
    private static final int ITEM_READ = 4;
    private static final int ITEM_HIDE = 5;
    private static final int ITEM_SHOW = 6;
    private static final int ITEM_DELETE = 7;

    private static final int ROW_HEADER = 0;
    private static final int ROW_SETTINGS = 1;
    private static final int ROW_GAP = 2;
    private static final int ROW_MEDIA = 3;
    private static final int ROWS_COUNT = 4;

    /** The photo is between the buttons of the header, the list starts under them. */
    private static final int HEADER_TOP_DP = 35;

    private static final int MEDIA_PAGE = 50;
    private static final int SIMILAR_REQUESTS = 4;
    private static final int SIMILAR_TIMEOUT = 10_000;
    private static final int MAX_SIMILAR_CHANNELS = 100;

    private final int themeId;
    private MessagesController.DialogFilter theme;

    private NestedLayout root;
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private SharedMediaLayout mediaLayout;
    /** The blur under the header: over the rows, and in the media while they are in the list, under their tabs. */
    private View rowsFadeView;
    private View mediaFadeView;
    private int pagesOverscanTop;
    /** The media fill the screen, their buttons are in the header. */
    private boolean mediaVisible;
    private BoolAnimator mediaAnimator;
    private BoolAnimator titleAnimator;

    private LinearLayout headerView;
    private BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private SimpleTextView nameView;
    private SimpleTextView subtitleView;
    private SimpleActionBarMenuItem editItem;
    private SimpleActionBarMenuItem otherItem;

    private final HashMap<Integer, FeedMediaLoader> loaders = new HashMap<>();
    private FeedMediaLoader searchLoader;
    /** The ids of posts of different channels can be the same, these are not. */
    private final HashMap<String, Integer> mediaKeys = new HashMap<>();

    private boolean outdated;
    private int recommendationsGeneration;

    public FeedThemeActivity(int themeId) {
        this.themeId = themeId;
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
        return theme != null;
    }

    @Override
    public boolean onFragmentCreate() {
        if (!updateTheme()) {
            return false;
        }
        if (isRecommendations() && !isHidden()) {
            getController().getRecommendations().open(this);
        }
        recommendationsGeneration = getController().getRecommendations().getGeneration();
        getNotificationCenter().addObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.feedRecommendationsUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.channelRecommendationsLoaded);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedRecommendationsUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.channelRecommendationsLoaded);
        destroyMedia();
        getController().getRecommendations().close(this);
        super.onFragmentDestroy();
    }

    private void destroyMedia() {
        for (FeedMediaLoader loader : loaders.values()) {
            loader.destroy();
        }
        loaders.clear();
        if (searchLoader != null) {
            searchLoader.destroy();
            searchLoader = null;
        }
        storiesGeneration++;
        stopSimilarChannels();
        if (mediaLayout != null) {
            mediaLayout.onDestroy();
            mediaLayout = null;
        }
    }

    @Override
    public void clearViews() {
        destroyMedia();
        super.clearViews();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.channelRecommendationsLoaded) {
            onSimilarChannelsLoaded((Long) args[0]);
            return;
        }
        if (id == NotificationCenter.feedRecommendationsUpdated && (!isRecommendations() || recommendationsGeneration == getController().getRecommendations().getGeneration())) {
            return;
        }
        outdated = true;
        if (!isPaused) {
            checkOutdated();
        }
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
        stopSimilarChannels();
        loadStories();
        mediaLayout.reloadFeed();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public View createView(Context context) {
        fragmentView = root = new NestedLayout(context);
        root.setClipChildren(false); // the pages of the media go under the header
        ThemeBind.backgroundColor(root, Theme.key_windowBackgroundGray, resourceProvider);

        createHeader(context);
        stories = new ThemeStoriesList(currentAccount, null);
        createMedia(context);
        createActionBar(); // after the media: their buttons are in the same pill
        createList(context);
        createGlass(context);
        applyInsets();
        updateHeader();
        loadStories();
        return fragmentView;
    }

    // the header

    private void createActionBar() {
        simpleActionBar.setBackButtonDrawable(new BackDrawable(false));
        simpleActionBar.setTitlesAlpha(0);
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (!mediaLayout.closeActionMode(true)) {
                        finishFragment();
                    }
                } else if (id == ITEM_EDIT) {
                    FeedSettingsActivity.openThemeSettings(FeedThemeActivity.this, theme);
                } else if (id == ITEM_SHORTCUT) {
                    getController().installShortcut(theme);
                } else if (id == ITEM_READ) {
                    getController().markFolderAsRead(themeId);
                    updateMenu();
                } else if (id == ITEM_HIDE || id == ITEM_SHOW) {
                    getController().setRecommendationsEnabled(id == ITEM_SHOW);
                    if (id == ITEM_HIDE) {
                        finishFragment();
                    } else {
                        getController().getRecommendations().open(FeedThemeActivity.this);
                    }
                } else if (id == ITEM_DELETE) {
                    FeedSettingsActivity.showDeleteAlert(FeedThemeActivity.this, theme, () -> finishFragment());
                }
            }
        });
        final SimpleActionBarMenu menu = simpleActionBar.createMenu();
        editItem = null;
        if (!isRecommendations()) {
            editItem = menu.addItem(ITEM_EDIT, R.drawable.group_edit_profile);
            editItem.setContentDescription(getString(R.string.Edit));
        }
        otherItem = menu.addItem(ITEM_OTHER, R.drawable.ic_ab_other);
        otherItem.setContentDescription(getString(R.string.AccDescrMoreOptions));
        otherItem.addSubItem(ITEM_READ, R.drawable.msg_markread, getString(R.string.MarkAllAsRead));
        otherItem.addSubItem(ITEM_SHORTCUT, R.drawable.msg_home, getString(R.string.AddShortcut));
        if (isRecommendations()) {
            otherItem.addSubItem(ITEM_HIDE, R.drawable.msg_archive_hide, getString(R.string.FeedThemeHide));
            otherItem.addSubItem(ITEM_SHOW, R.drawable.msg_stories_views, getString(R.string.FeedThemeShow));
        } else {
            otherItem.addSubItem(ITEM_DELETE, R.drawable.msg_delete, getString(R.string.FeedThemeDelete))
                .setColors(getThemedColor(Theme.key_text_RedRegular), getThemedColor(Theme.key_text_RedRegular));
        }
    }

    private void updateMenu() {
        final boolean hidden = isHidden();
        otherItem.setSubItemShown(ITEM_READ, !hidden && getController().getFolderUnreadCount(themeId) > 0);
        otherItem.setSubItemShown(ITEM_SHORTCUT, !hidden);
        if (isRecommendations()) {
            otherItem.setSubItemShown(ITEM_HIDE, !hidden);
            otherItem.setSubItemShown(ITEM_SHOW, hidden);
        }
    }

    private void createHeader(Context context) {
        headerView = new LinearLayout(context);
        headerView.setOrientation(LinearLayout.VERTICAL);
        headerView.setClipChildren(false);
        headerView.setTag(RecyclerListView.TAG_NOT_SECTION);
        headerView.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));

        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(48));
        final LinearLayout.LayoutParams params = LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL);
        params.topMargin = dp(HEADER_TOP_DP) - ActionBar.getCurrentActionBarHeight();
        headerView.addView(avatarView, params);

        nameView = new SimpleTextView(context);
        nameView.setTextSize(20);
        nameView.setTypeface(AndroidUtilities.bold());
        nameView.setGravity(Gravity.CENTER);
        nameView.setEllipsizeByGradient(true);
        ThemeBind.textColor(nameView, Theme.key_windowBackgroundWhiteBlackText, resourceProvider);
        headerView.addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 28, 24, 14, 24, 0));

        subtitleView = new SimpleTextView(context);
        subtitleView.setTextSize(14);
        subtitleView.setGravity(Gravity.CENTER);
        ThemeBind.textColor(subtitleView, Theme.key_windowBackgroundWhiteGrayText, resourceProvider);
        headerView.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 20, 24, 0, 24, 16));
    }

    private CharSequence getName(SimpleTextView textView) {
        textView.setEmojiCacheType(theme.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
        final CharSequence name = Emoji.replaceEmoji(theme.name, textView.getPaint().getFontMetricsInt(), false);
        return MessageObject.replaceAnimatedEmoji(name, theme.entities, textView.getPaint().getFontMetricsInt());
    }

    private void updateHeader() {
        getController().setFolderAvatar(avatarView, avatarDrawable, themeId, theme.name, "100_100");
        nameView.setText(getName(nameView));
        if (simpleActionBar.getTitleTextView() == null) {
            simpleActionBar.setTitle(theme.name);
        }
        simpleActionBar.setTitle(getName(simpleActionBar.getTitleTextView()));
        final int count = isRecommendations() ? isHidden() ? 0 : getController().getRecommendations().getChannelsCount() : theme.alwaysShow.size();
        final ArrayList<String> parts = new ArrayList<>();
        if (getController().isMainFolder(themeId)) {
            parts.add(getString(R.string.FeedMainTheme));
        }
        if (count > 0 || !isRecommendations()) {
            parts.add(formatPluralString("Channels", count));
        }
        subtitleView.setText(TextUtils.join(" • ", parts));
        updateMenu();
    }

    // the rows, the last of them is the media: they fill the screen and scroll together with it, as in a profile

    private void createList(Context context) {
        listView = new RecyclerListView(context, resourceProvider) {
            @Override
            protected boolean allowSelectChildAtPosition(View child) {
                return child != mediaLayout;
            }

            @Override
            public boolean hasOverlappingRendering() {
                return false;
            }

            @Override
            protected void requestChildOnScreen(View child, View focused) {

            }

            @Override
            public void invalidate() {
                super.invalidate();
                if (fragmentView != null) {
                    fragmentView.invalidate();
                }
            }

            @Override
            public boolean onInterceptTouchEvent(MotionEvent e) {
                if (mediaLayout != null && mediaLayout.isDragMode()) {
                    return false;
                }
                return super.onInterceptTouchEvent(e);
            }
        };
        listView.setLegacySections(false);
        listView.setSections();
        listView.applyPaddingToSections = false;
        listView.setVerticalScrollBarEnabled(false);
        listView.setItemAnimator(null);
        listView.setClipToPadding(false);
        listView.setClipChildren(false);
        listView.setHideIfEmpty(false);
        layoutManager = new LinearLayoutManager(context) {
            @Override
            protected void calculateExtraLayoutSpace(@NonNull RecyclerView.State state, @NonNull int[] extraLayoutSpace) {
                super.calculateExtraLayoutSpace(state, extraLayoutSpace);
                // the rows stay above the list's top, under the header and its blur
                extraLayoutSpace[0] = Math.max(extraLayoutSpace[0], getHeaderBarHeight());
            }

            @Override
            public boolean supportsPredictiveItemAnimations() {
                return false;
            }
        };
        layoutManager.mIgnoreTopPadding = false;
        listView.setLayoutManager(layoutManager);
        listView.setGlowColor(0);
        listView.setAdapter(new RowsAdapter());
        listView.setOnItemClickListener((view, position) -> {
            if (position == ROW_SETTINGS) {
                FeedSettingsActivity.openThemeSettings(this, theme);
            }
        });
        listView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && getParentActivity() != null) {
                    AndroidUtilities.hideKeyboard(getParentActivity().getCurrentFocus());
                }
                mediaLayout.scrollingByUser = listView.scrollingByUser;
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                checkScroll(true);
                mediaLayout.setPinnedToTop(mediaLayout.getY() <= 0);
            }
        });
        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private class RowsAdapter extends RecyclerListView.SelectionAdapter {
        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == ROW_SETTINGS;
        }

        @Override
        public int getItemCount() {
            return ROWS_COUNT;
        }

        @Override
        public int getItemViewType(int position) {
            return position;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final View view;
            if (viewType == ROW_HEADER) {
                view = headerView;
                AndroidUtilities.removeFromParent(view);
            } else if (viewType == ROW_SETTINGS) {
                view = new TextCell(getContext(), resourceProvider);
                view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            } else if (viewType == ROW_GAP) {
                view = new View(getContext());
                view.setTag(RecyclerListView.TAG_NOT_SECTION);
                view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, dp(7.33f)));
            } else {
                view = mediaLayout;
                AndroidUtilities.removeFromParent(view);
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (position == ROW_SETTINGS) {
                ((TextCell) holder.itemView).setTextAndIcon(getString(R.string.FeedThemeSettings), R.drawable.msg_customize, false);
            }
        }
    }

    private int getHeaderBarHeight() {
        return mSystemInsets.top + ActionBar.getCurrentActionBarHeight();
    }

    private boolean isMediaInList() {
        return mediaLayout != null && mediaLayout.getParent() == listView && mediaLayout.isAttachedToWindow();
    }

    private void checkScroll(boolean animated) {
        if (listView == null || mediaLayout == null || listView.getChildCount() == 0) {
            return;
        }
        if (isMediaInList()) {
            mediaLayout.setVisibleHeight(listView.getMeasuredHeight() - mediaLayout.getTop());
        }
        setMediaVisible(isMediaInList() && mediaLayout.getTop() <= 0 || simpleActionBar.isSearchFieldVisible(), animated);
        // the name goes to the header when its place is under it
        final View row = layoutManager.findViewByPosition(ROW_HEADER);
        titleAnimator.setValue(row == null || row.getTop() + nameView.getBottom() < 0, animated);
    }

    private void setMediaVisible(boolean visible, boolean animated) {
        if (mediaVisible == visible) {
            return;
        }
        mediaVisible = visible;
        mediaAnimator.setValue(visible, animated);
        checkPagesVisibleOverscan();
        // the media's buttons take the place of the page's; both have a menu, the same button at the end of the pill
        final boolean optionsAnimated = animated && !mediaLayout.hasSimpleOptions();
        if (editItem != null) {
            editItem.setShown(!visible, animated);
        }
        otherItem.setShown(!visible, optionsAnimated);
        mediaLayout.setSimpleMenuItemsAllowed(visible, animated, optionsAnimated);
        mediaLayout.scrollSlidingTextTabStrip.setOpen(visible);
    }

    /** Above the media there are the rows until the media reach the header. */
    private void checkPagesVisibleOverscan() {
        if (mediaLayout != null) {
            mediaLayout.setPagesVisibleOverscanTop(mediaVisible || mediaAnimator.getFloatValue() > 0 ? Integer.MAX_VALUE : 0);
        }
    }

    // the glass, as in a profile

    private void createGlass(Context context) {
        final BaseFragmentSimpleGlass glass = getBaseSimpleGlass();
        glass.setViews(root, simpleActionBar, resourceProvider);
        simpleActionBar.setBackground(null);

        mediaVisible = false;
        mediaAnimator = new BoolAnimator(0, (id, factor, fraction, callee) -> {
            checkPagesVisibleOverscan();
            glassEngine.invalidate();
        }, CubicBezierInterpolator.DEFAULT, 150);
        titleAnimator = new BoolAnimator(1, (id, factor, fraction, callee) -> simpleActionBar.setTitlesAlpha(factor), CubicBezierInterpolator.EASE_OUT_QUINT, 380);

        final ViewGroupPartRenderer rows = new ViewGroupPartRenderer(listView, root, (canvas, child, drawingTime) -> child == mediaLayout || listView.drawChild(canvas, child, drawingTime));
        rows.ignoreBlurCap = true;
        glass.setCapture((canvas, position) -> {
            if (mediaLayout == null) {
                return;
            }
            final float media = isMediaInList() ? mediaAnimator.getFloatValue() : 0f;
            if (media < 1f) {
                // the rows' cards are the sections of the list, the renderer of its children does not draw them
                Blur3Utils.captureRelativeParent(listView::captureSectionsBackgrounds, canvas, position, listView, root);
                rows.capture(canvas, position);
            }
            if (media > 0f) {
                // over the media only they are under the glass
                final float mediaTop = media < 1f ? listView.getY() + mediaLayout.getY() : Float.MAX_VALUE;
                canvas.drawRect(position.left, position.top, position.right, Math.min(position.bottom, mediaTop),
                    Theme.fillingPaint(Theme.multAlpha(getThemedColor(Theme.key_windowBackgroundGray), media)));
            }
            mediaLayout.capturePages(canvas, position, root);
        });

        mediaFadeView = new View(context);
        mediaFadeView.setAlpha(0);
        mediaLayout.addPagesOverlay(mediaFadeView, 0);
        mediaFadeView.setBackground(glass.createActionBarFadeDrawable(mediaFadeView));
        rowsFadeView = new View(context);
        rowsFadeView.setAlpha(0);
        rowsFadeView.setBackground(glass.createActionBarFadeDrawable(rowsFadeView));
        root.addView(rowsFadeView, root.indexOfChild(simpleActionBar), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));
        // they follow the list every frame
        root.getViewTreeObserver().addOnPreDrawListener(() -> {
            updateFades();
            return true;
        });

        glassEngine.addScrolledView(listView);
        mediaLayout.setPagesGlassEngine(glassEngine);
        mediaLayout.setOnTopPanelShiftChanged(this::applyInsets);
    }

    /** One blur at a time, at the same place: the media's while they are in the list, otherwise the one over the rows. */
    private void updateFades() {
        if (mediaLayout == null || listView == null) {
            return;
        }
        final View row = layoutManager.findViewByPosition(ROW_HEADER);
        final float alpha = row == null ? listView.getChildCount() > 0 ? 1f : 0f : MathUtils.clamp(-row.getTop() / (float) dp(12), 0f, 1f);
        final boolean media = isMediaInList();
        rowsFadeView.setAlpha(media ? 0 : alpha);
        rowsFadeView.setVisibility(!media && alpha > 0 ? View.VISIBLE : View.GONE);
        mediaFadeView.setAlpha(media ? alpha : 0);
        int height = getHeaderBarHeight();
        if (media) {
            mediaFadeView.setTranslationY(-(listView.getY() + mediaLayout.getY()));
            // it grows by the tabs of the media (and the player above them) as they come up to the header
            height += Math.max(0, dp(44) + Math.max(0, mediaLayout.getTopPanelShift()) - Math.max(0, (int) mediaLayout.getY()));
        }
        setFadeHeight(rowsFadeView, height);
        setFadeHeight(mediaFadeView, height);
    }

    private static void setFadeHeight(View view, int height) {
        if (view.getLayoutParams().height == height) {
            return;
        }
        view.getLayoutParams().height = height;
        if (view.isLaidOut()) {
            view.setBottom(view.getTop() + height); // on each frame of the scroll, without a layout pass
        } else {
            view.requestLayout();
        }
    }

    private void applyInsets() {
        if (listView == null || mediaLayout == null) {
            return;
        }
        final int headerHeight = getHeaderBarHeight();
        AndroidUtilities.setViewLayoutMargins(listView, 0, headerHeight, 0, 0);
        listView.setSectionsOverscanTop(headerHeight);
        // the list starts under the header: the tabs go up a bit, 7dp under its buttons
        final int tabsTop = SharedMediaLayout.getPagesTabsTop(headerHeight) - headerHeight;
        pagesOverscanTop = headerHeight + tabsTop + BaseFragmentSimpleGlass.getOverscan(mSystemInsets.top);
        mediaLayout.setPagesInsets(tabsTop, pagesOverscanTop, BaseFragmentSimpleGlass.getOverscan(mSystemInsets.bottom), mSystemInsets.bottom);
        checkPagesVisibleOverscan();
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        applyInsets();
    }

    /** The scroll goes from the rows to the list of the open tab and back, see the one of {@link ProfileActivity}. */
    private class NestedLayout extends FrameLayout implements NestedScrollingParent3 {
        private final NestedScrollingParentHelper nestedScrollingParentHelper = new NestedScrollingParentHelper(this);

        NestedLayout(Context context) {
            super(context);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (mediaLayout != null && mediaLayout.isInFastScroll() && mediaLayout.isPinnedToTop()) {
                return mediaLayout.dispatchFastScrollEvent(ev);
            }
            if (mediaLayout != null && mediaLayout.checkPinchToZoom(ev)) {
                return true;
            }
            return super.dispatchTouchEvent(ev);
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            checkScroll(false);
        }

        @Override
        public void onNestedScroll(@NonNull View target, int dxConsumed, int dyConsumed, int dxUnconsumed, int dyUnconsumed, int type, @NonNull int[] consumed) {
            if (target != listView || !isMediaInList()) {
                return;
            }
            final RecyclerListView innerListView = mediaLayout.getCurrentListView();
            try {
                if (mediaLayout.getTop() == 0) {
                    consumed[1] = dyUnconsumed;
                    innerListView.scrollBy(0, dyUnconsumed);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> {
                    if (innerListView != null && innerListView.getAdapter() != null) {
                        innerListView.getAdapter().notifyDataSetChanged();
                    }
                });
            }
        }

        @Override
        public void onNestedScroll(@NonNull View target, int dxConsumed, int dyConsumed, int dxUnconsumed, int dyUnconsumed, int type) {

        }

        @Override
        public void onNestedPreScroll(@NonNull View target, int dx, int dy, @NonNull int[] consumed, int type) {
            if (target != listView || !isMediaInList()) {
                return;
            }
            final boolean searchVisible = simpleActionBar.isSearchFieldVisible();
            final RecyclerListView innerListView = mediaLayout.getCurrentListView();
            final int t = mediaLayout.getTop();
            if (dy < 0) {
                boolean scrolledInner = false;
                if (t <= 0 && innerListView != null) {
                    final int pos = ((LinearLayoutManager) innerListView.getLayoutManager()).findFirstVisibleItemPosition();
                    if (pos != RecyclerView.NO_POSITION) {
                        final RecyclerView.ViewHolder holder = innerListView.findViewHolderForAdapterPosition(pos);
                        final int top = holder != null ? holder.itemView.getTop() : -1;
                        final int paddingTop = innerListView.getPaddingTop();
                        if (top != paddingTop || pos != 0) {
                            consumed[1] = pos != 0 ? dy : Math.max(dy, top - paddingTop);
                            innerListView.scrollBy(0, dy);
                            scrolledInner = true;
                        }
                    }
                }
                if (searchVisible) {
                    if (!scrolledInner && t < 0) {
                        consumed[1] = dy - Math.max(t, dy);
                    } else {
                        consumed[1] = dy;
                    }
                }
            } else if (searchVisible) {
                consumed[1] = dy;
                if (t > 0) {
                    consumed[1] -= dy;
                }
                if (innerListView != null && consumed[1] > 0) {
                    innerListView.scrollBy(0, consumed[1]);
                }
            }
        }

        @Override
        public boolean onStartNestedScroll(@NonNull View child, @NonNull View target, int axes, int type) {
            return axes == ViewCompat.SCROLL_AXIS_VERTICAL;
        }

        @Override
        public void onNestedScrollAccepted(@NonNull View child, @NonNull View target, int axes, int type) {
            nestedScrollingParentHelper.onNestedScrollAccepted(child, target, axes);
        }

        @Override
        public void onStopNestedScroll(@NonNull View target, int type) {
            nestedScrollingParentHelper.onStopNestedScroll(target);
        }

        @Override
        public void onStopNestedScroll(@NonNull View child) {

        }
    }

    // the media

    private void createMedia(Context context) {
        final SharedMediaLayout.SharedMediaPreloader preloader = new SharedMediaLayout.SharedMediaPreloader(null);
        for (int type = 0; type <= MediaDataController.MEDIA_GIF; type++) {
            preloader.getLastMediaCount()[type] = 1; // not known, all the tabs are shown
        }
        mediaLayout = new SharedMediaLayout(context, 0, preloader, 0, null, null, null, SharedMediaLayout.TAB_PHOTOVIDEO, 0, this, this, SharedMediaLayout.VIEW_TYPE_PROFILE_ACTIVITY, resourceProvider, getBaseSimpleGlass().factory) {
            @Override
            protected FeedMediaSource getFeed() {
                return FeedThemeActivity.this;
            }

            @Override
            protected void onSearchStateChanged(boolean expanded) {
                AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
                listView.stopScroll();
                checkScroll(true);
            }
        };
        mediaLayout.setTag(RecyclerListView.TAG_NOT_SECTION);
        mediaLayout.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.MATCH_PARENT));
    }

    @Override
    public void scrollToSharedMedia() {
        layoutManager.scrollToPositionWithOffset(ROW_MEDIA, 0);
    }

    @Override
    public boolean onMemberClick(TLRPC.ChatParticipant participant, boolean b, boolean resultOnly, View view) {
        return false;
    }

    @Override
    public TLRPC.Chat getCurrentChat() {
        return null;
    }

    @Override
    public boolean isFragmentOpened() {
        return true;
    }

    @Override
    public RecyclerListView getListView() {
        return listView;
    }

    @Override
    public boolean canSearchMembers() {
        return false;
    }

    @Override
    public void updateSelectedMediaTabText() {

    }

    private static TLRPC.MessagesFilter getFilter(int type) {
        switch (type) {
            case MediaDataController.MEDIA_FILE:
                return new TLRPC.TL_inputMessagesFilterDocument();
            case MediaDataController.MEDIA_AUDIO:
                return new TLRPC.TL_inputMessagesFilterRoundVoice();
            case MediaDataController.MEDIA_URL:
                return new TLRPC.TL_inputMessagesFilterUrl();
            case MediaDataController.MEDIA_MUSIC:
                return new TLRPC.TL_inputMessagesFilterMusic();
            case MediaDataController.MEDIA_GIF:
                return new TLRPC.TL_inputMessagesFilterGif();
            case MediaDataController.MEDIA_PHOTOS_ONLY:
                return new TLRPC.TL_inputMessagesFilterPhotos();
            case MediaDataController.MEDIA_VIDEOS_ONLY:
                return new TLRPC.TL_inputMessagesFilterVideo();
            default:
                return new TLRPC.TL_inputMessagesFilterPhotoVideo();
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
            loaders.put(type, loader = new FeedMediaLoader(currentAccount, themeId, getFilter(type), ""));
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
        final FeedMediaLoader loader = loaders.remove(type);
        if (loader != null) {
            loader.destroy();
        }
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

    @Override
    public ArrayList<Integer> getTabs() {
        return getController().getMediaTabs();
    }

    @Override
    public void setTabs(ArrayList<Integer> tabs) {
        getController().setMediaTabs(tabs);
    }

    // similar channels: of all the channels of the theme, those that are similar to several of them come first

    private final ArrayDeque<Long> similarQueue = new ArrayDeque<>();
    private final HashSet<Long> similarRequested = new HashSet<>();
    private final HashMap<Long, Float> similarScores = new HashMap<>();
    @Nullable
    private ArrayList<TLRPC.Chat> similarChannels;
    private boolean similarLoading;
    private final Runnable similarTimeout = this::finishSimilarChannels;

    private void stopSimilarChannels() {
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        similarQueue.clear();
        similarRequested.clear();
        similarScores.clear();
        similarChannels = null;
        similarLoading = false;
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
        AndroidUtilities.runOnUIThread(this::requestSimilarChannels);
    }

    private void requestSimilarChannels() {
        if (!similarLoading) {
            return;
        }
        while (similarRequested.size() < SIMILAR_REQUESTS && !similarQueue.isEmpty()) {
            final long dialogId = similarQueue.poll();
            final MessagesController.ChannelRecommendations found = getMessagesController().getChannelRecommendations(dialogId);
            if (found != null) {
                addSimilarChannels(found);
            } else {
                similarRequested.add(dialogId);
            }
        }
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        if (similarRequested.isEmpty()) {
            finishSimilarChannels();
        } else {
            AndroidUtilities.runOnUIThread(similarTimeout, SIMILAR_TIMEOUT);
        }
    }

    private void onSimilarChannelsLoaded(long dialogId) {
        if (!similarLoading || !similarRequested.remove(dialogId)) {
            return;
        }
        final MessagesController.ChannelRecommendations found = getMessagesController().getCachedChannelRecommendations(dialogId);
        if (found != null) {
            addSimilarChannels(found);
        }
        requestSimilarChannels();
    }

    private void addSimilarChannels(MessagesController.ChannelRecommendations found) {
        for (int i = 0; i < found.chats.size(); i++) {
            final TLObject chat = found.chats.get(i);
            if (chat instanceof TLRPC.Chat) {
                final long id = ((TLRPC.Chat) chat).id;
                final Float score = similarScores.get(id);
                similarScores.put(id, (score != null ? score : 0) + 1f + 0.01f * (found.chats.size() - i) / found.chats.size());
            }
        }
    }

    /** With what has come, if some channels have not answered. */
    private void finishSimilarChannels() {
        AndroidUtilities.cancelRunOnUIThread(similarTimeout);
        similarRequested.clear();
        if (!similarQueue.isEmpty()) {
            requestSimilarChannels();
            return;
        }
        final ArrayList<Long> channels = getController().getChannels(themeId);
        final ArrayList<TLRPC.Chat> result = new ArrayList<>();
        for (long id : similarScores.keySet()) {
            final TLRPC.Chat chat = getMessagesController().getChat(id);
            if (ChatObject.isChannelAndNotMegaGroup(chat) && ChatObject.isNotInChat(chat) && !channels.contains(-id)) {
                result.add(chat);
            }
        }
        Collections.sort(result, (a, b) -> {
            final int order = Float.compare(similarScores.get(b.id), similarScores.get(a.id));
            return order != 0 ? order : Long.compare(b.id, a.id);
        });
        similarChannels = new ArrayList<>(result.subList(0, Math.min(result.size(), MAX_SIMILAR_CHANNELS)));
        similarLoading = false;
        if (mediaLayout != null) {
            mediaLayout.updateFeedSimilarChannels();
        }
    }

    @Override
    public ArrayList<TLRPC.Chat> getSimilarChannels() {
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
        if (isWaitingForRecommendations()) {
            return;
        }
        final ArrayList<TL_stories.StoryItem> found = new ArrayList<>();
        final ArrayList<Long> channels = new ArrayList<>();
        if (!isHidden()) {
            for (long dialogId : getController().getChannels(themeId)) {
                final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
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
            final TL_stories.TL_stories_getPeerStories req = new TL_stories.TL_stories_getPeerStories();
            req.peer = getMessagesController().getInputPeer(dialogId);
            final int requestId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (generation != storiesGeneration) {
                    return;
                }
                if (response instanceof TL_stories.TL_stories_peerStories) {
                    final TL_stories.TL_stories_peerStories res = (TL_stories.TL_stories_peerStories) response;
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
        if (mediaLayout != null) {
            mediaLayout.updateFeedStories();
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
                story.messageId = messageObjects.size();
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
    }

    // the screen

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        if (mediaLayout == null || listView == null) {
            return super.isSwipeBackEnabled(event);
        }
        if (!mediaLayout.isSwipeBackEnabled()) {
            return false;
        }
        final Rect rect = AndroidUtilities.rectTmp2;
        mediaLayout.getHitRect(rect);
        if (event != null && !rect.contains((int) event.getX(), (int) (event.getY() - listView.getY()))) {
            return super.isSwipeBackEnabled(event);
        }
        return mediaLayout.isCurrentTabFirst() && super.isSwipeBackEnabled(event);
    }

    @Override
    public boolean canBeginSlide() {
        return (mediaLayout == null || mediaLayout.isSwipeBackEnabled()) && super.canBeginSlide();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!super.onBackPressed(invoked)) {
            return false;
        }
        if (mediaLayout != null && mediaLayout.isActionModeShown()) {
            if (invoked) {
                mediaLayout.closeActionMode();
            }
            return false;
        }
        return true;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (fragmentView == null) {
            return;
        }
        if (mediaLayout != null) {
            mediaLayout.onResume();
        }
        if (updateTheme()) {
            updateHeader();
            checkOutdated();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mediaLayout != null) {
            mediaLayout.onPause();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mediaLayout != null) {
            mediaLayout.onConfigurationChanged(newConfig);
        }
    }
}
