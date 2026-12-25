package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.math.MathUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.utils.SearchTextWatcher;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.ChatAvatarContainer;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FilterTabsView;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.FragmentFloatingButton;
import org.telegram.ui.Components.FragmentSearchField;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.BlurredBackgroundColorProvider;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.source.GlassSourceRenderNode;

import java.util.ArrayList;
import java.util.HashSet;

import me.vkryl.android.animator.BoolAnimator;
import me.vkryl.android.animator.FactorAnimator;

/**
 * The "Feed" page of the main screen: the header, the tabs with the folders of the feed and the search. The posts of the
 * open folder are a {@link ChatActivity} in the feed mode.
 */
public class FeedActivity extends BaseFragment implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate, FactorAnimator.Target {

    private static final int ITEM_SEARCH = 1;
    private static final int ITEM_OPTIONS = 2;
    private static final int ITEM_DONE = 3;
    private static final int ITEM_FILTERS = 4;
    private static final int ITEM_CREATE_FOLDER = 5;

    private static final int ANIMATOR_SEARCH = 0;
    private static final int ANIMATOR_DONE = 1;

    /** How much of the feed's top is covered by the tabs, under the header: as in a group with topics. */
    private static final int TABS_FEED_HEIGHT_DP = DialogsActivity.FILTER_TABS_HEIGHT + 7;
    /** The folders that were opened lately keep their posts and place, like chats one has gone back from. */
    private static final int MAX_CACHED_PAGES = 3;

    private FeedLayout root;
    private FrameLayout pagesLayout;
    private HeaderBackground headerBackground;
    private FolderTabsView tabsView;
    private ChatAvatarContainer avatarContainer;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private ActionBarMenuItem searchItem;
    private ActionBarMenuItem optionsItem;
    private ActionBarMenuItem doneItem;
    private FragmentSearchField searchField;
    private SearchTextWatcher searchFieldWatcher;
    private ItemOptions folderOptions;

    private final BoolAnimator searchVisible = new BoolAnimator(ANIMATOR_SEARCH, this, CubicBezierInterpolator.EASE_OUT_QUINT, 350);
    private final BoolAnimator doneVisible = new BoolAnimator(ANIMATOR_DONE, this, CubicBezierInterpolator.EASE_OUT_QUINT, 350);

    private FrameLayout searchLayout;
    private RecyclerListView searchListView;
    private SearchAdapter searchAdapter;
    private StickerEmptyView searchEmptyView;
    private FlickerLoadingView searchLoadingView;
    private FeedSearch search;
    private boolean searching;

    /** A folder of the feed: its posts, or a hint when it has no channels. */
    private class Page {
        final int folderId;
        final ArrayList<Long> channels;
        @Nullable
        ChatActivity chat;
        View view;
        boolean resumed;
        boolean fullyVisible;
        /** The filters have changed: it is made again when it is needed. */
        boolean outdated;

        Page(int folderId, ArrayList<Long> channels) {
            this.folderId = folderId;
            this.channels = channels;
        }

        boolean isActual() {
            return !outdated && (folderId == 0 ? getFeed().getFolders().isEmpty() : getFeed().getFolder(folderId) != null) &&
                    new HashSet<>(channels).equals(new HashSet<>(getFeed().getChannels(folderId)));
        }
    }

    private Page page;
    /** The page that comes in (or goes back out) while the folder is being changed. */
    private Page nextPage;
    private boolean animatingForward;
    private final ArrayList<Page> cachedPages = new ArrayList<>();
    private final ArrayList<String> shownFolders = new ArrayList<>();

    private WindowInsetsCompat lastInsets;
    private boolean resumed;
    private boolean fullyVisible;
    private float actionModeFactor;

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
    }

    @Override
    public boolean onFragmentCreate() {
        search = new FeedSearch(currentAccount, classGuid, this::updateSearch);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedUnreadUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.didUpdateConnectionState);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedUnreadUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().removeObserver(this, NotificationCenter.didUpdateConnectionState);
        search.cancel();
        closePages();
        Bulletin.removeDelegate(this);
        super.onFragmentDestroy();
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public ActionBar createActionBar(Context context) {
        final ActionBar actionBar = new ActionBar(context, resourceProvider) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                return !searching && super.dispatchTouchEvent(ev);
            }
        };
        ThemeBind.actionBarItemsBackgroundColor(actionBar, Theme.key_actionBarDefaultSelector, getResourceProvider(), false);
        ThemeBind.actionBarItemsColor(actionBar, Theme.key_actionBarDefaultIcon, getResourceProvider(), false);
        return actionBar;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        searching = false;
        search.cancel();
        searchVisible.setValue(false, false);
        doneVisible.setValue(false, false);

        root = new FeedLayout(context);
        fragmentView = root;
        ThemeBind.backgroundColor(root, Theme.key_windowBackgroundWhite, resourceProvider);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            lastInsets = insets;
            dispatchInsets(page);
            dispatchInsets(nextPage);
            checkPositions();
            return WindowInsetsCompat.CONSUMED;
        });

        pagesLayout = new FrameLayout(context);
        root.addView(pagesLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        createSearchLayout(context);
        getBaseSimpleGlass().setViews(root, null, resourceProvider);
        getBaseSimpleGlass().setCapture(this::captureContent);
        createTabs(context);
        createHeader(context);

        Bulletin.addDelegate(this, new Bulletin.Delegate() {
            @Override
            public int getBottomOffset(int tag) {
                return getNavigationBarHeight() + dp(DialogsActivity.MAIN_TABS_HEIGHT + DialogsActivity.MAIN_TABS_MARGIN);
            }
        });

        updateTabs(false);
        openFolder();
        return fragmentView;
    }

    // the header

    private void createHeader(Context context) {
        headerBackground = new HeaderBackground(context);
        root.addView(headerBackground, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

        actionBar.setAddToContainer(false);
        actionBar.setCastShadows(false);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == ITEM_SEARCH) {
                    openSearch();
                } else if (id == ITEM_DONE) {
                    setTabsEditing(false);
                } else if (id == ITEM_FILTERS) {
                    presentFragment(FeedFiltersActivity.ofFeed());
                } else if (id == ITEM_CREATE_FOLDER) {
                    presentFragment(FilterCreateActivity.ofFeed(null, null));
                }
            }
        });

        // the header of a chat: the avatar and the name on one glass, the buttons on another
        avatarContainer = new ChatAvatarContainer(context, this, false, resourceProvider);
        avatarContainer.setGlassMode();
        avatarContainer.setClipChildren(false);
        avatarContainer.setOnClickListener(v -> openFolderSettings());
        actionBar.addView(avatarContainer, 0, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.MATCH_PARENT, Gravity.TOP | Gravity.LEFT, 0, 0, 100, 0));

        final ActionBarMenu menu = actionBar.createMenu();
        menu.bringToFront();
        searchItem = menu.addItem(ITEM_SEARCH, R.drawable.outline_header_search, resourceProvider);
        searchItem.setContentDescription(LocaleController.getString(R.string.Search));
        optionsItem = menu.addItem(ITEM_OPTIONS, R.drawable.ic_ab_other, resourceProvider);
        optionsItem.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        optionsItem.addSubItem(ITEM_FILTERS, R.drawable.msg_customize, LocaleController.getString(R.string.FeedFilters));
        optionsItem.addSubItem(ITEM_CREATE_FOLDER, R.drawable.msg_add, LocaleController.getString(R.string.FeedCreateFolder));
        doneItem = menu.addItem(ITEM_DONE, LocaleController.getString(R.string.Done).toUpperCase());
        doneItem.setVisibility(View.GONE);

        final BaseFragmentSimpleGlass glass = getBaseSimpleGlass();
        actionBar.setupGlass(glass.factory, BlurredBackgroundProviderImpl.topPanelChatActivity(resourceProvider));
        actionBar.setMenuGlass(glass.menuFactory, glass.menuGlassSource);
        actionBar.setMenuRise(dp(8));
        optionsItem.setSubMenuOverlayProvider(this::getSimpleMenuOverlay);

        AndroidUtilities.removeFromParent(actionBar);
        root.addView(actionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        createSearchField(context);
        updateFolderInfo();
        updateHeader();
    }

    private void openFolderSettings() {
        if (tabsView.isEditing()) {
            return;
        }
        // without folders it is the screen of the first one
        presentFragment(FilterCreateActivity.ofFeed(getFeed().getFolder(getFeed().getOpenedFolderId()), null));
    }

    /** The avatar, the name and the number of channels of the open folder. */
    private void updateFolderInfo() {
        if (avatarContainer == null) {
            return;
        }
        final MessagesController.DialogFilter folder = getFeed().getFolder(getFeed().getOpenedFolderId());
        final BackupImageView avatarView = avatarContainer.getAvatarImageView();
        final SimpleTextView titleView = avatarContainer.getTitleTextView();
        if (folder == null) {
            avatarView.setImageDrawable(null);
            avatarView.setVisibility(View.GONE);
            avatarContainer.setTitle(LocaleController.getString(R.string.FeedTitle));
        } else {
            avatarView.setVisibility(View.VISIBLE);
            getFeed().setFolderAvatar(avatarView, avatarDrawable, folder.id, folder.name);
            final Paint.FontMetricsInt fontMetricsInt = titleView.getPaint().getFontMetricsInt();
            titleView.setEmojiCacheType(folder.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
            avatarContainer.setTitle(MessageObject.replaceAnimatedEmoji(Emoji.replaceEmoji(folder.name, fontMetricsInt, false), folder.entities, fontMetricsInt));
        }
        String subtitle = null;
        switch (getConnectionsManager().getConnectionState()) {
            case ConnectionsManager.ConnectionStateWaitingForNetwork:
                subtitle = LocaleController.getString(R.string.WaitingForNetwork);
                break;
            case ConnectionsManager.ConnectionStateConnecting:
                subtitle = LocaleController.getString(R.string.Connecting);
                break;
            case ConnectionsManager.ConnectionStateUpdating:
                subtitle = LocaleController.getString(R.string.Updating);
                break;
            case ConnectionsManager.ConnectionStateConnectingToProxy:
                subtitle = LocaleController.getString(R.string.ConnectingToProxy);
                break;
        }
        if (subtitle == null && folder != null) {
            subtitle = LocaleController.formatPluralString("Channels", folder.alwaysShow.size());
        }
        avatarContainer.setSubtitle(subtitle);
        avatarContainer.getSubtitleTextView().setVisibility(subtitle == null ? View.GONE : View.VISIBLE);
        avatarContainer.requestLayout();
    }

    private int getHeaderHeight() {
        return AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight();
    }

    /** The background of the search field, as {@link DialogsActivity} draws it over the list of chats. */
    private class HeaderBackground extends View {
        private final BlurredBackgroundDrawable background;

        HeaderBackground(Context context) {
            super(context);
            background = getBaseSimpleGlass().frostedFactory.create(this, new BlurredBackgroundColorProvider() {
                @Override
                public int getShadowColor() {
                    return 0;
                }

                @Override
                public int getBackgroundColor() {
                    final int color = getThemedColor(Theme.key_windowBackgroundWhite);
                    if (getFrostedGlassSource() == null || !BlurredBackgroundProviderImpl.checkBlurEnabled(currentAccount, resourceProvider)) {
                        return ColorUtils.setAlphaComponent(color, 255);
                    }
                    final boolean isDark = resourceProvider != null ? resourceProvider.isDark() : Theme.isCurrentThemeDark();
                    return ColorUtils.setAlphaComponent(color, isDark ? ChatActivity.ACTION_BAR_BLUR_ALPHA : 216);
                }

                @Override
                public int getStrokeColorTop() {
                    return 0;
                }

                @Override
                public int getStrokeColorBottom() {
                    return 0;
                }
            });
            background.setRadius(0);
            background.setPadding(0);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), getHeaderHeight());
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            background.setBounds(0, 0, getWidth(), getHeight());
            background.draw(canvas);
        }
    }

    /** Everything that depends on the search, on the selected posts and on the editing of the tabs. */
    private void updateHeader() {
        if (actionBar == null || tabsView == null || avatarContainer == null) {
            return;
        }
        final float search = searchVisible.getFloatValue();

        // the header with the actions for the selected posts belongs to the chat, it is under this one
        final float headerAlpha = (1f - actionModeFactor) * (1f - search);
        actionBar.setAlpha(headerAlpha);
        actionBar.setVisibility(headerAlpha > 0 ? View.VISIBLE : View.INVISIBLE);
        headerBackground.setAlpha(search);
        headerBackground.setVisibility(search > 0 ? View.VISIBLE : View.INVISIBLE);

        final float done = doneVisible.getFloatValue();
        final float itemsAlpha = 1f - MathUtils.clamp(done * 2f, 0f, 1f);
        final float doneAlpha = MathUtils.clamp(done * 2f - 1f, 0f, 1f);
        FragmentFloatingButton.setAnimatedVisibility(searchItem, itemsAlpha);
        FragmentFloatingButton.setAnimatedVisibility(optionsItem, itemsAlpha);
        FragmentFloatingButton.setAnimatedVisibility(doneItem, doneAlpha);

        searchField.setAlpha(search);
        searchField.setTranslationY(-dp(4) * (1f - search));
        searchField.setVisibility(search > 0 ? View.VISIBLE : View.GONE);
        searchLayout.setAlpha(search);
        searchLayout.setVisibility(search > 0 ? View.VISIBLE : View.GONE);

        final float tabsAlpha = hasTabs() ? 1f - search : 0f;
        tabsView.setAlpha(tabsAlpha);
        tabsView.setVisibility(tabsAlpha > 0 ? View.VISIBLE : View.GONE);
        root.invalidate();

        for (BaseFragment fragment : getParentLayout() != null ? getParentLayout().getFragmentStack() : new ArrayList<BaseFragment>()) {
            if (fragment instanceof MainTabsActivity && ((MainTabsActivity) fragment).getCurrentVisibleFragment() == this) {
                ((MainTabsActivity) fragment).setTabsVisibleByTab(actionModeFactor == 0 && !searching);
            }
        }
    }

    @Override
    public void onFactorChanged(int id, float factor, float fraction, FactorAnimator callee) {
        updateHeader();
    }

    private void checkPositions() {
        if (searchField == null) {
            return;
        }
        final int header = getHeaderHeight();
        final int bottom = Math.max(getNavigationBarHeight(), getKeyboardHeight());
        setMargins(tabsView, BaseFragmentSimpleGlass.getPillGlassTop(AndroidUtilities.statusBarHeight) - dp(7), 0);
        setMargins(searchField, header - dp(DialogsActivity.SEARCH_FIELD_HEIGHT - 2), 0);
        if (searchListView.getPaddingTop() != header || searchListView.getPaddingBottom() != bottom) {
            searchListView.setPadding(0, header, 0, bottom);
        }
        setMargins(searchEmptyView, header, bottom);
        checkEmptyPagePosition(page);
        checkEmptyPagePosition(nextPage);
    }

    private void checkEmptyPagePosition(@Nullable Page page) {
        if (page != null && page.chat == null) {
            page.view.setPadding(0, getHeaderHeight() + (hasTabs() ? dp(TABS_FEED_HEIGHT_DP) : 0), 0, getNavigationBarHeight() + dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
        }
    }

    private static void setMargins(View view, int top, int bottom) {
        final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        if (lp.topMargin != top || lp.bottomMargin != bottom) {
            lp.topMargin = top;
            lp.bottomMargin = bottom;
            view.setLayoutParams(lp);
        }
    }

    private int getNavigationBarHeight() {
        return lastInsets != null ? AndroidUtilities.getDefaultWindowInsets(lastInsets, false).bottom : 0;
    }

    private int getKeyboardHeight() {
        return lastInsets != null ? lastInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
    }

    private void captureContent(Canvas canvas, RectF position) {
        canvas.drawColor(getThemedColor(Theme.key_windowBackgroundWhite));
        if (searching) {
            Blur3Utils.captureRelativeParent(searchListView, canvas, position, searchListView, root);
            return;
        }
        capturePage(canvas, position, page);
        capturePage(canvas, position, nextPage);
    }

    private final RectF capturePosition = new RectF();

    private void capturePage(Canvas canvas, RectF position, @Nullable Page page) {
        if (page == null || page.chat == null) {
            return;
        }
        final float x = page.view.getTranslationX();
        capturePosition.set(position);
        capturePosition.offset(-x, 0);
        if (!capturePosition.intersect(0, capturePosition.top, pagesLayout.getWidth(), capturePosition.bottom)) {
            return;
        }
        canvas.save();
        canvas.translate(x, 0);
        canvas.clipRect(capturePosition);
        page.chat.drawFeed(canvas, capturePosition);
        canvas.restore();
    }

    @Override
    public GlassSourceRenderNode getGlassSource() {
        return getBaseSimpleGlass().getGlassSource();
    }

    @Override
    public GlassSourceRenderNode getFrostedGlassSource() {
        return getBaseSimpleGlass().getFrostedGlassSource();
    }

    // the folders

    private class FolderTabsView extends FilterTabsView {
        FolderTabsView(Context context) {
            super(context, FeedActivity.this.resourceProvider);
            setSpreadTabs(true);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            getParent().requestDisallowInterceptTouchEvent(true);
            root.maybeStartTracking = false;
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        protected ArrayList<MessagesController.DialogFilter> getFilters() {
            return getFeed().getFolders();
        }

        @Override
        protected void saveFiltersOrder() {
            getFeed().onFoldersReordered();
        }
    }

    private boolean hasTabs() {
        return !getFeed().getFolders().isEmpty();
    }

    private void createTabs(Context context) {
        tabsView = new FolderTabsView(context);
        tabsView.setDelegate(new FilterTabsView.FilterTabsViewDelegate() {
            @Override
            public void onPageSelected(FilterTabsView.Tab tab, boolean forward) {
                final MessagesController.DialogFilter folder = getFolderByTab(tab.id);
                if (folder == null || page != null && folder.id == page.folderId) {
                    return;
                }
                setNextPage(folder.id, forward);
            }

            @Override
            public void onPageScrolled(float progress) {
                if (nextPage == null) {
                    return;
                }
                setPagesTranslation((animatingForward ? -progress : progress) * pagesLayout.getMeasuredWidth());
                if (progress == 1) {
                    commitNextPage();
                    tabsView.stopAnimatingIndicator();
                }
            }

            @Override
            public void onSamePageSelected() {
                onParentScrollToTop();
            }

            @Override
            public int getTabCounter(int tabId) {
                final MessagesController.DialogFilter folder = getFolderByTab(tabId);
                return folder != null ? getFeed().getFolderUnreadCount(folder.id) : 0;
            }

            @Override
            public boolean didSelectTab(FilterTabsView.TabView tabView, boolean selected) {
                return openFolderOptions(tabView);
            }

            @Override
            public boolean isTabMenuVisible() {
                return folderOptions != null && folderOptions.isShown();
            }

            @Override
            public void onDeletePressed(int id) {
                showDeleteAlert(getFolderByTab(id));
            }

            @Override
            public void onPageReorder(int fromId, int toId) {}

            @Override
            public boolean canPerformActions() {
                return !searching && actionModeFactor == 0;
            }
        });
        final BlurredBackgroundDrawable background = getBaseSimpleGlass().factory.create(tabsView, BlurredBackgroundProviderImpl.topPanelChatActivity(resourceProvider));
        background.setRadius(dp(18));
        background.setPadding(dp(6.666f));
        tabsView.setPadding(0, dp(7), 0, dp(7));
        tabsView.setBlurredBackground(background);
        root.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 0.334f, 0, 0.334f, 0));
    }

    @Nullable
    private MessagesController.DialogFilter getFolderByTab(int tabId) {
        final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
        return tabId >= 0 && tabId < folders.size() ? folders.get(tabId) : null;
    }

    private ArrayList<Long> getOpenedChannels() {
        return getFeed().getChannels(getFeed().getOpenedFolderId());
    }

    private void updateTabs(boolean animated) {
        if (tabsView == null) {
            return;
        }
        final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
        final ArrayList<String> newFolders = new ArrayList<>();
        for (int i = 0; i < folders.size(); i++) {
            final MessagesController.DialogFilter folder = folders.get(i);
            newFolders.add(folder.id + "_" + folder.title_noanimate + "_" + folder.name + "_" + (folder.entities != null ? folder.entities.hashCode() : 0));
        }
        if (tabsView.getTabsCount() == 0 || !shownFolders.equals(newFolders)) {
            shownFolders.clear();
            shownFolders.addAll(newFolders);
            root.stopPaging();
            tabsView.stopAnimatingIndicator();
            tabsView.removeTabs();
            for (int i = 0; i < folders.size(); i++) {
                final MessagesController.DialogFilter folder = folders.get(i);
                tabsView.addTab(i, folder.id, folder.name, folder.entities, folder.title_noanimate, false, false);
            }
            tabsView.selectTabWithStableId(getFeed().getOpenedFolderId());
            tabsView.finishAddingTabs(animated);
            tabsView.requestLayout();
        }
        if (folders.isEmpty() && tabsView.isEditing()) {
            setTabsEditing(false);
        }
        updateHeader();
    }

    private void setTabsEditing(boolean editing) {
        tabsView.setIsEditing(editing);
        doneVisible.setValue(editing, true);
    }

    private boolean openFolderOptions(FilterTabsView.TabView tabView) {
        if (searching || actionModeFactor > 0) {
            return false;
        }
        if (folderOptions != null && folderOptions.isShown()) {
            folderOptions.dismiss();
            folderOptions = null;
            return false;
        }
        final MessagesController.DialogFilter folder = getFolderByTab(tabView.getId());
        if (folder == null) {
            return false;
        }
        folderOptions = ItemOptions.makeOptions(this, tabView)
            .setScrimViewBackground(new Drawable() {
                private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                private final RectF bound = new RectF();

                {
                    paint.setColor(getThemedColor(Theme.key_actionBarDefaultSubmenuBackground));
                }

                @Override
                public void draw(@NonNull Canvas canvas) {
                    bound.set(getBounds());
                    bound.inset(0, (bound.height() - dp(28)) / 2f);
                    canvas.drawRoundRect(bound, dp(14), dp(14), paint);
                }

                @Override
                public void setAlpha(int alpha) {
                    paint.setAlpha(alpha);
                }

                @Override
                public void setColorFilter(@Nullable ColorFilter colorFilter) {}

                @Override
                public int getOpacity() {
                    return PixelFormat.TRANSPARENT;
                }
            })
            .addIf(getFeed().getFolders().size() > 1, R.drawable.tabs_reorder, LocaleController.getString(R.string.FilterReorder), () -> setTabsEditing(true))
            .add(R.drawable.msg_edit, LocaleController.getString(R.string.FilterEdit), () -> presentFragment(FilterCreateActivity.ofFeed(folder, null)))
            .addIf(getFeed().getFolderUnreadCount(folder.id) > 0, R.drawable.msg_markread, LocaleController.getString(R.string.MarkAllAsRead), () -> getFeed().markFolderAsRead(folder.id))
            .add(R.drawable.msg_delete, LocaleController.getString(R.string.FilterDeleteItem), true, () -> showDeleteAlert(folder))
            .setDimAlpha(0x60)
            .setGravity(Gravity.LEFT)
            .translate(dp(-12), dp(-4))
            .show();
        return true;
    }

    private void showDeleteAlert(@Nullable MessagesController.DialogFilter folder) {
        if (folder == null || getParentActivity() == null) {
            return;
        }
        final AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(LocaleController.getString(R.string.FilterDelete));
        builder.setMessage(LocaleController.getString(R.string.FilterDeleteAlert));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton(LocaleController.getString(R.string.Delete), (dialog, which) -> getFeed().removeFolder(folder));
        final AlertDialog alertDialog = builder.create();
        showDialog(alertDialog);
        final TextView button = (TextView) alertDialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            ThemeBind.textColor(button, Theme.key_text_RedBold, resourceProvider);
        }
    }

    // the posts

    /** Shows the open folder of {@link FeedController} at once. */
    private void openFolder() {
        if (fragmentView == null || getParentLayout() == null) {
            return;
        }
        root.stopPaging();
        final Page oldPage = page;
        page = null;
        if (oldPage != null) {
            // before the next one is made: it saves the place where the user stopped
            pausePage(oldPage);
            detachPage(oldPage);
        }
        page = obtainPage(getFeed().getOpenedFolderId());
        page.view.setTranslationX(0);
        resumePage(page);
        onPageChanged();
    }

    private void onPageChanged() {
        actionModeFactor = 0;
        updateFolderInfo();
        updateHeader();
        updateStatusBar();
        if (tabsView != null) {
            tabsView.checkTabsCounter();
        }
    }

    /** The page is on the screen after this, not resumed yet. */
    private Page obtainPage(int folderId) {
        for (int i = cachedPages.size() - 1; i >= 0; i--) {
            final Page cached = cachedPages.get(i);
            if (!cached.isActual()) {
                cachedPages.remove(i);
                closePage(cached);
            }
        }
        for (int i = 0; i < cachedPages.size(); i++) {
            if (cachedPages.get(i).folderId == folderId) {
                final Page cached = cachedPages.remove(i);
                AndroidUtilities.removeFromParent(cached.view);
                pagesLayout.addView(cached.view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
                dispatchInsets(cached);
                return cached;
            }
        }
        final Page newPage = new Page(folderId, getFeed().getChannels(folderId));
        if (!newPage.channels.isEmpty()) {
            createChat(newPage);
        }
        if (newPage.chat == null) {
            newPage.view = createEmptyView(getContext(), folderId);
            pagesLayout.addView(newPage.view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            checkEmptyPagePosition(newPage);
        }
        return newPage;
    }

    private void createChat(Page page) {
        final Bundle args = new Bundle();
        args.putLong("chat_id", -page.channels.get(0));
        args.putInt("feed_folder", page.folderId);
        final ChatActivity chat = new ChatActivity(args);
        if (!chat.onFragmentCreate()) {
            return;
        }
        chat.setFeedDelegate(factor -> {
            if (this.page == page && actionModeFactor != factor) {
                actionModeFactor = factor;
                updateHeader();
            }
        });
        chat.setParentLayout(getParentLayout());
        page.chat = chat;
        page.view = chat.performCreateView(getContext());
        AndroidUtilities.removeFromParent(page.view);
        pagesLayout.addView(page.view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        chat.setFeedTabsHeight(dp(TABS_FEED_HEIGHT_DP));
        chat.openFeedInstantly();
        glassEngine.addScrolledView(chat.getChatListView());
        dispatchInsets(page);
    }

    private void dispatchInsets(@Nullable Page page) {
        if (page != null && page.chat != null && lastInsets != null) {
            ViewCompat.dispatchApplyWindowInsets(page.view, lastInsets);
        }
    }

    private void resumePage(@Nullable Page page) {
        if (page == null || page.chat == null) {
            return;
        }
        if (resumed && !page.resumed) {
            page.resumed = true;
            page.chat.onResume();
        }
        if (fullyVisible && !page.fullyVisible) {
            page.fullyVisible = true;
            page.chat.onBecomeFullyVisible();
        }
    }

    private void pausePage(@Nullable Page page) {
        if (page == null || page.chat == null) {
            return;
        }
        if (page.fullyVisible) {
            page.fullyVisible = false;
            page.chat.onBecomeFullyHidden();
        }
        if (page.resumed) {
            page.resumed = false;
            page.chat.onPause();
        }
    }

    /** Takes a paused page off the screen. It is kept for the case the user comes back to the folder. */
    private void detachPage(Page page) {
        if (page.chat == null || !page.isActual()) {
            closePage(page);
            return;
        }
        page.chat.onRemoveFromParent();
        AndroidUtilities.removeFromParent(page.view);
        page.view.setTranslationX(0);
        cachedPages.add(page);
        if (cachedPages.size() > MAX_CACHED_PAGES) {
            closePage(cachedPages.remove(0));
        }
    }

    private void closePage(Page page) {
        pausePage(page);
        AndroidUtilities.removeFromParent(page.view);
        if (page.chat != null) {
            page.chat.setFeedDelegate(null);
            page.chat.onFragmentDestroy();
            page.chat.setParentLayout(null);
            page.chat = null;
        }
    }

    private void closePages() {
        if (root != null) {
            root.stopPaging();
        }
        if (page != null) {
            closePage(page);
            page = null;
        }
        for (int i = 0; i < cachedPages.size(); i++) {
            closePage(cachedPages.get(i));
        }
        cachedPages.clear();
    }

    @Nullable
    private ChatActivity getChat() {
        return page != null ? page.chat : null;
    }

    // changing the folder: by a swipe or a tap on a tab, as in the list of chats

    private void setNextPage(int folderId, boolean forward) {
        dropNextPage();
        animatingForward = forward;
        nextPage = obtainPage(folderId);
        setPagesTranslation(0);
    }

    private void setPagesTranslation(float x) {
        if (page != null) {
            page.view.setTranslationX(x);
        }
        if (nextPage != null) {
            nextPage.view.setTranslationX(x + (animatingForward ? pagesLayout.getMeasuredWidth() : -pagesLayout.getMeasuredWidth()));
        }
        root.invalidate();
    }

    /** The user went back to the folder that was open. */
    private void dropNextPage() {
        if (nextPage != null) {
            final Page oldPage = nextPage;
            nextPage = null;
            detachPage(oldPage);
        }
        if (page != null) {
            page.view.setTranslationX(0);
        }
    }

    /** The other page becomes the open one. The old one stays in its place on the screen. */
    private void swapPages() {
        final Page oldPage = page;
        pausePage(oldPage);
        page = nextPage;
        nextPage = oldPage;
        getFeed().setOpenedFolderId(page.folderId);
        resumePage(page);
        onPageChanged();
    }

    private void commitNextPage() {
        if (nextPage == null) {
            return;
        }
        swapPages();
        dropNextPage();
    }

    private class FeedLayout extends FrameLayout {
        private final int maximumVelocity;
        private boolean maybeStartTracking;
        private boolean startedTracking;
        private int startedTrackingPointerId;
        private int startedTrackingX;
        private int startedTrackingY;
        private float additionalOffset;
        private VelocityTracker velocityTracker;
        private AnimatorSet tabsAnimation;
        private boolean tabsAnimationInProgress;
        private boolean backAnimation;

        FeedLayout(Context context) {
            super(context);
            maximumVelocity = ViewConfiguration.get(context).getScaledMaximumFlingVelocity();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            checkPositions();
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        @Override
        protected void dispatchDraw(@NonNull Canvas canvas) {
            glassEngine.invalidate();
            super.dispatchDraw(canvas);
        }

        private boolean canSwipe(MotionEvent ev) {
            final ChatActivity chat = getChat();
            return getParentLayout() != null && tabsView != null && !tabsView.isEditing() && !searching && page != null &&
                    !getParentLayout().checkTransitionAnimation() && !getParentLayout().isInPreviewMode() && !getParentLayout().isPreviewOpenAnimationInProgress() &&
                    (chat == null || chat.canSwipeFeedFolders()) && (ev == null || startedTracking || ev.getY() > getHeaderHeight());
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return isAnimationInProgress() || tabsView != null && tabsView.isAnimatingIndicator() || onTouchEvent(ev);
        }

        @Override
        public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
            if (maybeStartTracking && !startedTracking) {
                onTouchEvent(null);
            }
            super.requestDisallowInterceptTouchEvent(disallowIntercept);
        }

        private boolean prepareForMoving(MotionEvent ev, boolean forward) {
            final int id = tabsView.getNextPageId(forward);
            final MessagesController.DialogFilter folder = getFolderByTab(id);
            if (folder == null) {
                return false;
            }
            getParent().requestDisallowInterceptTouchEvent(true);
            maybeStartTracking = false;
            startedTracking = true;
            startedTrackingX = (int) (ev.getX() + additionalOffset);
            actionBar.setEnabled(false);
            tabsView.setEnabled(false);
            setNextPage(folder.id, forward);
            return true;
        }

        private boolean isAnimationInProgress() {
            if (tabsAnimationInProgress && nextPage != null) {
                if (backAnimation) {
                    if (Math.abs(page.view.getTranslationX()) < 1) {
                        finishAnimation();
                    }
                } else if (Math.abs(nextPage.view.getTranslationX()) < 1) {
                    finishAnimation();
                }
            }
            return tabsAnimationInProgress;
        }

        private void cancelAnimation() {
            if (tabsAnimation != null) {
                tabsAnimation.removeAllListeners();
                tabsAnimation.cancel();
                tabsAnimation = null;
            }
            tabsAnimationInProgress = false;
        }

        private void finishAnimation() {
            cancelAnimation();
            if (backAnimation) {
                dropNextPage();
            } else {
                commitNextPage();
                selectTab(page, 1f);
            }
            stopTracking();
        }

        private void stopTracking() {
            maybeStartTracking = false;
            startedTracking = false;
            if (actionBar != null) {
                actionBar.setEnabled(true);
            }
            if (tabsView != null) {
                tabsView.setEnabled(true);
            }
        }

        /** Ends the change of the folder at once: a tapped tab opens, a page that is still held by a finger goes back. */
        void stopPaging() {
            final boolean commit = tabsAnimationInProgress ? !backAnimation : !startedTracking;
            cancelAnimation();
            if (nextPage != null) {
                if (commit) {
                    commitNextPage();
                } else {
                    dropNextPage();
                }
                tabsView.stopAnimatingIndicator();
                selectTab(page, 1f);
            }
            stopTracking();
        }

        private void selectTab(@Nullable Page page, float progress) {
            final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
            for (int i = 0; page != null && i < folders.size(); i++) {
                if (folders.get(i).id == page.folderId) {
                    tabsView.selectTabWithId(i, progress);
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!canSwipe(ev)) {
                return false;
            }
            final int width = getMeasuredWidth();
            if (ev != null) {
                if (velocityTracker == null) {
                    velocityTracker = VelocityTracker.obtain();
                }
                velocityTracker.addMovement(ev);
            }
            if (ev != null && ev.getAction() == MotionEvent.ACTION_DOWN && isAnimationInProgress()) {
                // the page is caught on its way
                startedTracking = true;
                startedTrackingPointerId = ev.getPointerId(0);
                startedTrackingX = (int) ev.getX();
                cancelAnimation();
                final boolean nextTouched = animatingForward ?
                        startedTrackingX >= width + page.view.getTranslationX() :
                        startedTrackingX < width + nextPage.view.getTranslationX();
                if (nextTouched) {
                    swapPages();
                    animatingForward = !animatingForward;
                    additionalOffset = page.view.getTranslationX();
                    selectTab(page, 1f);
                    selectTab(nextPage, Math.abs(additionalOffset) / width);
                } else {
                    additionalOffset = page.view.getTranslationX();
                }
            } else if (ev != null && ev.getAction() == MotionEvent.ACTION_DOWN) {
                additionalOffset = 0;
            }
            if (ev != null && ev.getAction() == MotionEvent.ACTION_DOWN && !startedTracking && !maybeStartTracking && tabsView.getVisibility() == VISIBLE) {
                startedTrackingPointerId = ev.getPointerId(0);
                maybeStartTracking = true;
                startedTrackingX = (int) ev.getX();
                startedTrackingY = (int) ev.getY();
                velocityTracker.clear();
            } else if (ev != null && ev.getAction() == MotionEvent.ACTION_MOVE && ev.getPointerId(0) == startedTrackingPointerId) {
                int dx = (int) (ev.getX() - startedTrackingX + additionalOffset);
                final int dy = Math.abs((int) ev.getY() - startedTrackingY);
                if (startedTracking && (animatingForward && dx > 0 || !animatingForward && dx < 0)) {
                    if (!prepareForMoving(ev, dx < 0)) {
                        maybeStartTracking = true;
                        startedTracking = false;
                        selectTab(nextPage, 0);
                        dropNextPage();
                    }
                }
                if (maybeStartTracking && !startedTracking) {
                    final float touchSlop = AndroidUtilities.getPixelsInCM(0.3f, true);
                    final int dxLocal = (int) (ev.getX() - startedTrackingX);
                    if (Math.abs(dxLocal) >= touchSlop && Math.abs(dxLocal) > dy) {
                        prepareForMoving(ev, dx < 0);
                    }
                } else if (startedTracking && nextPage != null) {
                    setPagesTranslation(dx);
                    selectTab(nextPage, Math.abs(dx) / (float) width);
                }
            } else if (ev == null || ev.getPointerId(0) == startedTrackingPointerId && (ev.getAction() == MotionEvent.ACTION_CANCEL || ev.getAction() == MotionEvent.ACTION_UP || ev.getAction() == MotionEvent.ACTION_POINTER_UP)) {
                float velX = 0;
                float velY = 0;
                if (velocityTracker != null && ev != null && ev.getAction() != MotionEvent.ACTION_CANCEL) {
                    velocityTracker.computeCurrentVelocity(1000, maximumVelocity);
                    velX = velocityTracker.getXVelocity();
                    velY = velocityTracker.getYVelocity();
                    if (!startedTracking && maybeStartTracking && Math.abs(velX) >= 3000 && Math.abs(velX) > Math.abs(velY)) {
                        prepareForMoving(ev, velX < 0);
                    }
                }
                if (startedTracking && nextPage != null) {
                    settle(width, velX, velY);
                } else {
                    stopTracking();
                }
                if (velocityTracker != null) {
                    velocityTracker.recycle();
                    velocityTracker = null;
                }
            }
            return startedTracking;
        }

        private void settle(int width, float velX, float velY) {
            final float x = page.view.getTranslationX();
            if (additionalOffset != 0) {
                if (Math.abs(velX) > 1500) {
                    backAnimation = animatingForward ? velX > 0 : velX < 0;
                } else if (animatingForward) {
                    backAnimation = nextPage.view.getTranslationX() > (width >> 1);
                } else {
                    backAnimation = x < (width >> 1);
                }
            } else {
                backAnimation = Math.abs(x) < width / 3.0f && (Math.abs(velX) < 3500 || Math.abs(velX) < Math.abs(velY));
            }
            final int outside = animatingForward ? width : -width;
            final float dx = backAnimation ? Math.abs(x) : width - Math.abs(x);
            final Page incoming = nextPage;
            final ObjectAnimator pageAnimator = ObjectAnimator.ofFloat(page.view, View.TRANSLATION_X, backAnimation ? 0 : -outside);
            pageAnimator.addUpdateListener(animation -> {
                if (tabsAnimationInProgress) {
                    selectTab(incoming, Math.abs((float) animation.getAnimatedValue()) / width);
                    invalidate();
                }
            });
            tabsAnimation = new AnimatorSet();
            tabsAnimation.playTogether(
                pageAnimator,
                ObjectAnimator.ofFloat(nextPage.view, View.TRANSLATION_X, backAnimation ? outside : 0)
            );
            tabsAnimation.setInterpolator(pagesInterpolator);

            final int halfWidth = width / 2;
            final float distanceRatio = Math.min(1.0f, 1.0f * dx / (float) width);
            final float distance = (float) halfWidth + (float) halfWidth * AndroidUtilities.distanceInfluenceForSnapDuration(distanceRatio);
            velX = Math.abs(velX);
            final int duration;
            if (velX > 0) {
                duration = 4 * Math.round(1000.0f * Math.abs(distance / velX));
            } else {
                duration = (int) ((dx / width + 1.0f) * 100.0f);
            }
            tabsAnimation.setDuration(Math.max(150, Math.min(duration, 600)));
            tabsAnimation.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animator) {
                    if (tabsAnimation == animator) {
                        finishAnimation();
                    }
                }
            });
            tabsAnimationInProgress = true;
            startedTracking = false;
            tabsAnimation.start();
        }
    }

    private static final Interpolator pagesInterpolator = t -> {
        --t;
        return t * t * t * t * t + 1.0F;
    };

    /** The channels of the open folder have changed. */
    private void checkPage() {
        if (fragmentView == null || page == null) {
            return;
        }
        if (page.folderId != getFeed().getOpenedFolderId() || !page.isActual()) {
            openFolder();
        } else if (page.chat == null) {
            updateEmptyView(page.view, page.folderId);
        }
    }

    private void onFiltersChanged() {
        if (page != null) {
            page.outdated = true;
        }
        for (int i = 0; i < cachedPages.size(); i++) {
            cachedPages.get(i).outdated = true;
        }
        if (resumed) {
            checkPage();
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.feedFoldersUpdated) {
            updateTabs(true);
            updateFolderInfo();
            checkPage();
        } else if (id == NotificationCenter.feedFiltersUpdated) {
            onFiltersChanged();
        } else if (id == NotificationCenter.feedUnreadUpdated) {
            if (tabsView != null) {
                tabsView.checkTabsCounter();
            }
        } else if (id == NotificationCenter.dialogsNeedReload) {
            checkPage();
        } else if (id == NotificationCenter.didUpdateConnectionState) {
            updateFolderInfo();
        }
    }

    // nothing to show yet

    private View createEmptyView(Context context, int folderId) {
        final LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setClickable(true);
        ThemeBind.backgroundColor(layout, Theme.key_windowBackgroundWhite, resourceProvider);
        layout.addView(new FiltersSetupActivity.HintInnerCell(context, R.raw.filters, null), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final ButtonWithCounterView button = new ButtonWithCounterView(context, resourceProvider);
        button.setRound();
        button.setOnClickListener(v -> presentFragment(FilterCreateActivity.ofFeed(getFeed().getFolder(folderId), null)));
        layout.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 40, 0, 40, 0));
        layout.addView(new RadialProgressView(context, resourceProvider), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        updateEmptyView(layout, folderId);
        return layout;
    }

    private void updateEmptyView(View view, int folderId) {
        final LinearLayout layout = (LinearLayout) view;
        // the added channels are there, only their place in the chat list is not known yet
        final boolean loading = getFeed().hasPendingChannels(folderId);
        final boolean hasFolder = getFeed().getFolder(folderId) != null;
        final FiltersSetupActivity.HintInnerCell hint = (FiltersSetupActivity.HintInnerCell) layout.getChildAt(0);
        final ButtonWithCounterView button = (ButtonWithCounterView) layout.getChildAt(1);
        hint.setText(LocaleController.getString(hasFolder ? R.string.FeedNoChannels : R.string.FeedNoFolders));
        button.setText(LocaleController.getString(hasFolder ? R.string.FeedAddChannels : R.string.CreateNewFilter), false);
        hint.setVisibility(loading ? View.GONE : View.VISIBLE);
        button.setVisibility(loading ? View.GONE : View.VISIBLE);
        layout.getChildAt(2).setVisibility(loading ? View.VISIBLE : View.GONE);
    }

    // the search in the open folder

    private void createSearchField(Context context) {
        searchField = new FragmentSearchField(context, resourceProvider);
        searchField.setPadding(dp(4), dp(4), dp(4), dp(4));
        searchField.editText.setHint(LocaleController.getString(R.string.Search));
        searchField.editText.setContentDescription(LocaleController.getString(R.string.Search));
        searchField.setupBlurredBackground(getBaseSimpleGlass().factory.create(searchField, BlurredBackgroundProviderImpl.topPanel(resourceProvider)));
        searchField.setBlurredBackgroundVisibility(1f);
        searchField.setCloseButtonOnClickListener(this::closeSearch);
        searchField.editText.addTextChangedListener(searchFieldWatcher = new SearchTextWatcher(searchField.editText, new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchExpand() {
                setSearching(true);
            }

            @Override
            public void onSearchCollapse() {
                setSearching(false);
            }

            @Override
            public void onTextChanged(EditText editText) {
                if (searching) {
                    search.search(getFeed().getOpenedFolderId(), getOpenedChannels(), editText.getText().toString().trim());
                }
            }
        }));
        searchFieldWatcher.setDoNotCloseAfterFieldEmpty();
        root.addView(searchField, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, DialogsActivity.SEARCH_FIELD_HEIGHT, Gravity.TOP, 7, 0, 7, 0));
    }

    private void openSearch() {
        root.stopPaging();
        searchFieldWatcher.toggleSearch(true);
        AndroidUtilities.runOnUIThread(() -> {
            if (searching && searchField != null) {
                searchField.editText.requestFocus();
                AndroidUtilities.showKeyboard(searchField.editText);
            }
        }, 100);
    }

    private void closeSearch() {
        searchField.editText.getText().clear();
        AndroidUtilities.hideKeyboard(searchField.editText);
        searchField.editText.clearFocus();
        searchFieldWatcher.toggleSearch(false);
    }

    private void createSearchLayout(Context context) {
        searchLayout = new FrameLayout(context);
        searchLayout.setClickable(true);
        ThemeBind.backgroundColor(searchLayout, Theme.key_windowBackgroundWhite, resourceProvider);
        searchLayout.setVisibility(View.GONE);

        searchListView = new RecyclerListView(context, resourceProvider);
        searchListView.setClipToPadding(false);
        searchListView.setVerticalScrollBarEnabled(false);
        searchListView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        searchListView.setAdapter(searchAdapter = new SearchAdapter(context));
        searchListView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= search.getResults().size()) {
                return;
            }
            final MessageObject messageObject = search.getResults().get(position);
            closeSearch();
            if (getChat() != null) {
                getChat().scrollFeedToPost(messageObject);
            }
        });
        searchListView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    AndroidUtilities.hideKeyboard(searchField.editText);
                }
            }

            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                final LinearLayoutManager layoutManager = (LinearLayoutManager) recyclerView.getLayoutManager();
                if (layoutManager.findLastVisibleItemPosition() >= searchAdapter.getItemCount() - 5) {
                    recyclerView.post(search::loadMore);
                }
            }
        });
        glassEngine.addScrolledView(searchListView);
        searchLayout.addView(searchListView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        searchLoadingView = new FlickerLoadingView(context, resourceProvider);
        searchLoadingView.setViewType(FlickerLoadingView.DIALOG_CELL_TYPE);
        searchEmptyView = new StickerEmptyView(context, searchLoadingView, StickerEmptyView.STICKER_TYPE_SEARCH, resourceProvider);
        searchEmptyView.title.setText(LocaleController.getString(R.string.NoResult));
        searchEmptyView.subtitle.setVisibility(View.GONE);
        searchEmptyView.addView(searchLoadingView, 0);
        searchEmptyView.setVisibility(View.GONE);
        searchLayout.addView(searchEmptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        root.addView(searchLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private void setSearching(boolean value) {
        if (searching == value) {
            return;
        }
        searching = value;
        if (!value) {
            search.cancel();
        }
        updateSearch();
        searchField.setCloseButtonVisible(value);
        searchVisible.setValue(value, true);
        updateHeader();
        updateStatusBar();
    }

    private void updateSearch() {
        if (searchAdapter == null) {
            return;
        }
        searchAdapter.notifyDataSetChanged();
        final boolean empty = search.getResults().isEmpty() && search.getQuery().length() > 0;
        searchEmptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        searchEmptyView.showProgress(search.isLoading(), false);
    }

    private class SearchAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        SearchAdapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return search.getResults().size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final DialogCell cell = new DialogCell(null, context, false, true, currentAccount, resourceProvider);
            cell.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            final DialogCell cell = (DialogCell) holder.itemView;
            final MessageObject messageObject = search.getResults().get(position);
            cell.useSeparator = position != getItemCount() - 1;
            cell.setDialog(messageObject.getDialogId(), messageObject, messageObject.messageOwner.date, true, false);
        }
    }

    // a page of the main screen

    @Override
    public boolean canParentTabsSlide(MotionEvent ev, boolean forward) {
        if (fragmentView == null || searching || actionModeFactor > 0 || tabsView.isEditing() || getChat() != null && !getChat().canSwipeFeedFolders()) {
            return false;
        }
        if (ev.getY() < getHeaderHeight()) {
            return true;
        }
        final boolean isFirstTab = tabsView.getTabsCount() < 2 || tabsView.getCurrentTabId() == tabsView.getFirstTabId();
        final boolean isLastTab = tabsView.getTabsCount() < 2 || tabsView.getCurrentTabId() == tabsView.getLastTabId();
        return forward ? isLastTab : isFirstTab;
    }

    @Override
    public void onParentScrollToTop() {
        final ChatActivity chat = getChat();
        if (chat != null && !searching) {
            chat.scrollFeedToEnd();
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (hasShownSheet()) {
            if (invoked) closeSheet();
            return false;
        }
        if (folderOptions != null && folderOptions.isShown()) {
            if (invoked) {
                folderOptions.dismiss();
                folderOptions = null;
            }
            return false;
        }
        if (tabsView != null && tabsView.isEditing()) {
            if (invoked) setTabsEditing(false);
            return false;
        }
        if (searching) {
            if (invoked) closeSearch();
            return false;
        }
        final ChatActivity chat = getChat();
        if (chat != null && !chat.onBackPressed(invoked)) {
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (!resumed) {
            resumed = true;
            updateTabs(false);
            checkPage();
            updateFolderInfo();
            resumePage(page);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (resumed) {
            if (root != null) {
                root.stopPaging();
            }
            if (page != null && page.resumed) {
                page.resumed = false;
                page.chat.onPause();
            }
            resumed = false;
        }
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        if (!fullyVisible) {
            fullyVisible = true;
            if (page != null && page.chat != null && !page.fullyVisible) {
                page.fullyVisible = true;
                page.chat.onBecomeFullyVisible();
            }
        }
    }

    @Override
    public void onBecomeFullyHidden() {
        super.onBecomeFullyHidden();
        if (fullyVisible) {
            if (page != null && page.fullyVisible) {
                page.fullyVisible = false;
                page.chat.onBecomeFullyHidden();
            }
            fullyVisible = false;
        }
        if (tabsView != null && tabsView.isEditing()) {
            setTabsEditing(false);
        }
    }

    @Override
    public void clearViews() {
        // the posts are created again with the new views, on the same place
        closePages();
        super.clearViews();
        root = null;
        pagesLayout = null;
        tabsView = null;
        avatarContainer = null;
        searchField = null;
        searchAdapter = null;
        shownFolders.clear();
    }

    private void updateStatusBar() {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.needCheckSystemBarColors, true);
    }

    @Override
    public boolean isLightStatusBar() {
        if (!searching && getChat() != null) {
            return getChat().isLightStatusBar();
        }
        return ColorUtils.calculateLuminance(getThemedColor(Theme.key_windowBackgroundWhite)) > 0.7f;
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        final ChatActivity chat = getChat();
        if (chat != null) {
            chat.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        final ChatActivity chat = getChat();
        if (chat != null) {
            chat.onActivityResultFragment(requestCode, resultCode, data);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        final ChatActivity chat = getChat();
        super.onConfigurationChanged(newConfig);
        if (chat != null) {
            chat.onConfigurationChanged(newConfig);
        }
    }

    @Override
    public void onThemeColorsChanged() {
        final ChatActivity chat = getChat();
        super.onThemeColorsChanged();
        if (chat != null) {
            chat.onThemeColorsChanged();
        }
    }

    @Override
    public void addThemeColorKeys(HashSet<Integer> keys) {
        final ChatActivity chat = getChat();
        super.addThemeColorKeys(keys);
        if (chat != null) {
            chat.addThemeColorKeys(keys);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        final ChatActivity chat = getChat();
        return chat != null ? chat.getThemeDescriptions() : super.getThemeDescriptions();
    }
}
