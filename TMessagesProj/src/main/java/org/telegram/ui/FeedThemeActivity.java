package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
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
import org.telegram.ui.Adapters.FiltersView;
import org.telegram.ui.Cells.ContextLinkCell;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Cells.SharedAudioCell;
import org.telegram.ui.Cells.SharedDocumentCell;
import org.telegram.ui.Cells.SharedLinkCell;
import org.telegram.ui.Cells.SharedPhotoVideoCell;
import org.telegram.ui.Cells.SharedPhotoVideoCell2;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.RecyclerPagerView;
import org.telegram.ui.Components.SearchViewPager;
import org.telegram.ui.Components.SiblingRecyclerPagerLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.Components.ViewPagerFixed;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.Stories.StoriesController;
import org.telegram.ui.Stories.StoriesListPlaceProvider;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;

import me.vkryl.android.animator.BoolAnimator;

/** The page of a feed's theme: its photo and name, and the media of the posts that the theme shows. */
public class FeedThemeActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate, FilteredSearchView.UiCallback {

    private static final int ITEM_EDIT = 1;
    private static final int ITEM_OTHER = 2;
    private static final int ITEM_SEARCH = 3;
    private static final int ITEM_READ = 4;
    private static final int ITEM_HIDE = 5;
    private static final int ITEM_SHOW = 6;
    private static final int ITEM_DELETE = 7;
    private static final int ITEM_GO_TO = 8;
    private static final int ITEM_FORWARD = 9;

    private static final int ID_SETTINGS = 1;

    private static final int TAB_STORIES = 0;
    private static final int TAB_MEDIA = 1;
    private static final int TABS_COUNT = 7;

    /** The photo is between the buttons of the header. */
    private static final int HEADER_TOP_DP = 35;

    private final int themeId;
    private MessagesController.DialogFilter theme;

    private SiblingRecyclerPagerLayout scrollCoordinator;
    private UniversalRecyclerView listView;
    private View pagesBoundary;
    private int pagesRow = RecyclerView.NO_POSITION;
    private RecyclerPagerView pager;
    private FrameLayout tabsContainer;
    private View listTopOverlay;
    private BoolAnimator listScrolledAnimator;
    private BoolAnimator tabsPinnedAnimator;
    private BoolAnimator titleAnimator;

    private LinearLayout headerView;
    private BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private SimpleTextView nameView;
    private SimpleTextView subtitleView;
    private SimpleActionBarMenuItem otherItem;
    private SimpleActionBarMenuItem goToItem;

    private final View[] pages = new View[TABS_COUNT];
    private final FeedMediaLoader[] loaders = new FeedMediaLoader[TABS_COUNT];
    private final FiltersView.MediaFilterData[] filters = new FiltersView.MediaFilterData[] {
        null,
        FiltersView.filters[0],
        FiltersView.filters[2],
        FiltersView.filters[3],
        FiltersView.filters[1],
        FiltersView.filters[4],
        new FiltersView.MediaFilterData(R.drawable.search_media_filled, R.string.SharedGIFsTab2, new TLRPC.TL_inputMessagesFilterGif(), FiltersView.FILTER_TYPE_MEDIA)
    };
    private float contentTop;
    private boolean outdated;
    private int recommendationsGeneration;

    private final LinkedHashMap<FilteredSearchView.MessageHashId, MessageObject> selected = new LinkedHashMap<>();

    public FeedThemeActivity(int themeId) {
        this.themeId = themeId;
    }

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
    }

    private boolean isRecommendations() {
        return themeId == FeedRecommendations.FOLDER_ID;
    }

    /** Only the recommendations can be hidden. */
    private boolean isHidden() {
        return getFeed().getFolder(themeId) == null;
    }

    private boolean updateTheme() {
        theme = null;
        for (MessagesController.DialogFilter folder : getFeed().getAllFolders()) {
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
            getFeed().getRecommendations().open();
        }
        recommendationsGeneration = getFeed().getRecommendations().getGeneration();
        getNotificationCenter().addObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.feedRecommendationsUpdated);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFiltersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedRecommendationsUpdated);
        destroyPages();
        super.onFragmentDestroy();
    }

    private void destroyPages() {
        for (int i = 0; i < TABS_COUNT; i++) {
            if (loaders[i] != null) {
                loaders[i].destroy();
                loaders[i] = null;
            }
            if (pages[i] instanceof StoriesPage) {
                ((StoriesPage) pages[i]).generation++;
            }
            pages[i] = null;
        }
    }

    @Override
    public void clearViews() {
        destroyPages();
        super.clearViews();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.feedRecommendationsUpdated) {
            if (!isRecommendations() || recommendationsGeneration == getFeed().getRecommendations().getGeneration() && !waitingForRecommendations) {
                return;
            }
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
        recommendationsGeneration = getFeed().getRecommendations().getGeneration();
        updateHeader();
        hideActionMode();
        for (int i = 0; i < TABS_COUNT; i++) {
            if (pages[i] != null) {
                fillPage(i);
            }
        }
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
        scrollCoordinator = new SiblingRecyclerPagerLayout(context);
        scrollCoordinator.setCommonInsetsManagedExternally(true);
        scrollCoordinator.setGeometry(new SiblingRecyclerPagerLayout.Geometry() {
            @Override
            public float tabsPinnedTop(SiblingRecyclerPagerLayout parent) {
                // the glass of the tabs (inset by 9.66dp) 7dp under the header's buttons
                return Math.max(0, BaseFragmentSimpleGlass.getPillGlassTop(mSystemInsets.top) - dp(9.66f));
            }

            @Override
            public int pageBottomInset(SiblingRecyclerPagerLayout parent) {
                return mSystemInsets.bottom;
            }

            @Override
            public void onTabsPinnedChanged(boolean pinned) {
                if (tabsPinnedAnimator != null) {
                    tabsPinnedAnimator.setValue(pinned, true);
                }
            }

            @Override
            public void onTabsPositionChanged(float top) {
                setContentTop(top + tabsContainer.getMeasuredHeight());
            }
        });
        pagesBoundary = scrollCoordinator.createBoundarySpacer(context);
        ThemeBind.backgroundColor(scrollCoordinator, Theme.key_windowBackgroundGray, resourceProvider);

        createActionBar();
        createHeader(context);

        listView = new UniversalRecyclerView(this, this::fillItems, this::onItemClick, null);
        listView.setSections();
        listView.adapter.setApplyBackground(false);
        listView.setCaptureSectionsDecoratorAllowed(true);
        listView.setClipToPadding(false);
        listView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        listView.setLayoutManager(listView.layoutManager = scrollCoordinator.createCommonLayoutManager(context));

        createPager(context);
        scrollCoordinator.setCommonRecyclerView(listView, () -> pagesRow);
        scrollCoordinator.setPager(pager, page -> page instanceof StoriesPage ? ((StoriesPage) page).recyclerView : ((FilteredSearchView) page).recyclerListView);
        scrollCoordinator.setTabs(tabsContainer, LayoutHelper.WRAP_CONTENT);
        tabsContainer.setLayoutParams(LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, -4, 0, -4, 0));

        fragmentView = scrollCoordinator;
        createGlass(context);
        applyScrollInsets();
        updateHeader();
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
                    if (actionModeShowing()) {
                        hideActionMode();
                    } else {
                        finishFragment();
                    }
                } else if (id == ITEM_EDIT) {
                    FeedSettingsActivity.openThemeSettings(FeedThemeActivity.this, theme);
                } else if (id == ITEM_SEARCH) {
                    FeedActivity.searchIn(FeedThemeActivity.this, themeId);
                } else if (id == ITEM_READ) {
                    getFeed().markFolderAsRead(themeId);
                    updateMenu();
                } else if (id == ITEM_HIDE || id == ITEM_SHOW) {
                    getFeed().setRecommendationsEnabled(id == ITEM_SHOW);
                    if (id == ITEM_HIDE) {
                        finishFragment();
                    } else {
                        getFeed().getRecommendations().open();
                    }
                } else if (id == ITEM_DELETE) {
                    FeedSettingsActivity.showDeleteAlert(FeedThemeActivity.this, theme, () -> finishFragment());
                } else if (id == ITEM_GO_TO) {
                    if (selected.size() == 1) {
                        goToMessage(selected.values().iterator().next());
                    }
                } else if (id == ITEM_FORWARD) {
                    forwardSelected();
                }
            }
        });
        final SimpleActionBarMenu menu = simpleActionBar.createMenu();
        if (!isRecommendations()) {
            menu.addItem(ITEM_EDIT, R.drawable.group_edit_profile).setContentDescription(getString(R.string.Edit));
        }
        otherItem = menu.addItem(ITEM_OTHER, R.drawable.ic_ab_other);
        otherItem.setContentDescription(getString(R.string.AccDescrMoreOptions));
        otherItem.addSubItem(ITEM_SEARCH, R.drawable.msg_search, getString(R.string.Search));
        otherItem.addSubItem(ITEM_READ, R.drawable.msg_markread, getString(R.string.MarkAllAsRead));
        if (isRecommendations()) {
            otherItem.addSubItem(ITEM_HIDE, R.drawable.msg_archive_hide, getString(R.string.FeedThemeHide));
            otherItem.addSubItem(ITEM_SHOW, R.drawable.msg_archive_show, getString(R.string.FeedThemeShow));
        } else {
            otherItem.addSubItem(ITEM_DELETE, R.drawable.msg_delete, getString(R.string.FeedThemeDelete))
                .setColors(getThemedColor(Theme.key_text_RedRegular), getThemedColor(Theme.key_text_RedRegular));
        }
    }

    private void updateMenu() {
        final boolean hidden = isHidden();
        otherItem.setSubItemShown(ITEM_SEARCH, !hidden);
        otherItem.setSubItemShown(ITEM_READ, !hidden && getFeed().getFolderUnreadCount(themeId) > 0);
        if (isRecommendations()) {
            otherItem.setSubItemShown(ITEM_HIDE, !hidden);
            otherItem.setSubItemShown(ITEM_SHOW, hidden);
        }
    }

    private void createHeader(Context context) {
        headerView = new LinearLayout(context);
        headerView.setOrientation(LinearLayout.VERTICAL);

        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(48));
        headerView.addView(avatarView, LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL));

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
        getFeed().setFolderAvatar(avatarView, avatarDrawable, themeId, theme.name, "100_100");
        nameView.setText(getName(nameView));
        if (simpleActionBar.getTitleTextView() == null) {
            simpleActionBar.setTitle(theme.name);
        }
        simpleActionBar.setTitle(getName(simpleActionBar.getTitleTextView()));
        final int count = isRecommendations() ? isHidden() ? 0 : getFeed().getRecommendations().getChannelsCount() : theme.alwaysShow.size();
        final ArrayList<String> parts = new ArrayList<>();
        if (getFeed().isMainFolder(themeId)) {
            parts.add(getString(R.string.FeedMainTheme));
        }
        if (count > 0 || !isRecommendations()) {
            parts.add(formatPluralString("Channels", count));
        }
        subtitleView.setText(TextUtils.join(" • ", parts));
        updateMenu();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }

    private void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asCustomShadow(headerView, LayoutHelper.WRAP_CONTENT));
        items.add(UItem.asButton(ID_SETTINGS, R.drawable.msg_customize, getString(R.string.FeedThemeSettings)));
        pagesRow = items.size();
        items.add(UItem.asCustomShadow(pagesBoundary, LayoutHelper.WRAP_CONTENT));
    }

    private void onItemClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_SETTINGS) {
            FeedSettingsActivity.openThemeSettings(this, theme);
        }
    }

    // the glass, as on the screen of the stars

    private void createGlass(Context context) {
        getBaseSimpleGlass().setViews(scrollCoordinator, listView, simpleActionBar, resourceProvider);
        simpleActionBar.setBackground(null);
        listTopOverlay = new View(context);
        scrollCoordinator.addView(listTopOverlay, scrollCoordinator.indexOfChild(tabsContainer), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 0, Gravity.TOP));
        listTopOverlay.setBackground(getBaseSimpleGlass().createActionBarFadeDrawable(listTopOverlay));
        listScrolledAnimator = new BoolAnimator(0, (id, factor, fraction, callee) -> updateTopOverlay(), CubicBezierInterpolator.EASE_OUT_QUINT, 380);
        tabsPinnedAnimator = new BoolAnimator(1, (id, factor, fraction, callee) -> updateTopOverlay(), CubicBezierInterpolator.EASE_OUT_QUINT, 380);
        titleAnimator = new BoolAnimator(2, (id, factor, fraction, callee) -> simpleActionBar.setTitlesAlpha(factor), CubicBezierInterpolator.EASE_OUT_QUINT, 380);
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                updateScrolled(true);
            }
        });
        updateScrolled(false);

        getBaseSimpleGlass().setClipView(scrollCoordinator);
        glassEngine.addScrolledView(pager);
        final SiblingRecyclerPagerLayout.ScrollCapture capture = (canvas, bounds, view) -> {
            final RecyclerListView recycler = (RecyclerListView) view;
            Blur3Utils.captureRelativeParent(recycler, canvas, bounds, recycler, scrollCoordinator);
        };
        getBaseSimpleGlass().setCapture((canvas, bounds) -> scrollCoordinator.captureScrollingContent(canvas, bounds, capture));
        tabsContainer.setBackground(getBaseSimpleGlass().factory.create(tabsContainer)
            .setColorProvider(BlurredBackgroundProviderImpl.simpleActionBar(resourceProvider))
            .setPadding(dp(9.66f))
            .setRadius(dp(18)));
    }

    private void updateScrolled(boolean animated) {
        listScrolledAnimator.setValue(listView.canScrollVertically(-1), animated);
        // the name goes to the header when its place is under it
        final View row = listView.layoutManager.findViewByPosition(0);
        final boolean nameHidden = row == null ? listView.getChildCount() > 0 : listView.getTop() + row.getTop() + nameView.getBottom() < mSystemInsets.top + ActionBar.getCurrentActionBarHeight();
        titleAnimator.setValue(nameHidden, animated);
    }

    private void updateTopOverlay() {
        if (listTopOverlay != null && listScrolledAnimator != null && tabsPinnedAnimator != null) {
            listTopOverlay.setTranslationY(-(1f - listScrolledAnimator.getFloatValue()) * ActionBar.getCurrentActionBarHeight() - (1f - tabsPinnedAnimator.getFloatValue()) * dp(44));
        }
    }

    private void applyScrollInsets() {
        if (listView == null) {
            return;
        }
        BaseFragmentSimpleGlass.setListViewParams(listView, mSystemInsets.top, mSystemInsets.bottom, dp(HEADER_TOP_DP), 0);
        final ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) listView.getLayoutParams();
        scrollCoordinator.setVerticalBleed(-margins.topMargin, -margins.bottomMargin);
        scrollCoordinator.invalidateGeometry();
        final ViewGroup.LayoutParams params = listTopOverlay.getLayoutParams();
        final int height = mSystemInsets.top + ActionBar.getCurrentActionBarHeight() + dp(44);
        if (params.height != height) {
            params.height = height;
            listTopOverlay.setLayoutParams(params);
        }
        updateTopOverlay();
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        applyScrollInsets();
    }

    // the pages

    private void createPager(Context context) {
        pager = new RecyclerPagerView(context, resourceProvider, scrollCoordinator);
        pager.setPosition(TAB_MEDIA);
        pager.setAdapter(new ViewPagerFixed.Adapter() {
            @Override
            public int getItemCount() {
                return TABS_COUNT;
            }

            @Override
            public int getItemViewType(int position) {
                return position;
            }

            @Override
            public View createView(int viewType) {
                if (pages[viewType] == null) {
                    pages[viewType] = createPage(viewType);
                    fillPage(viewType);
                }
                return pages[viewType];
            }

            @Override
            public void bindView(View view, int position, int viewType) {
                pager.onPageBound(view);
            }

            @Override
            public CharSequence getItemTitle(int position) {
                return position == TAB_STORIES ? getString(R.string.FeedThemeStories) : filters[position].getTitle();
            }
        });
        tabsContainer = new FrameLayout(context);
        tabsContainer.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabsContainer.addView(pager.createTabsView(true, ViewPagerFixed.SELECTOR_TYPE_BUBBLE_STYLE), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP));
    }

    private View createPage(int tab) {
        if (tab == TAB_STORIES) {
            final StoriesPage page = new StoriesPage(getContext());
            glassEngine.addScrolledView(page.recyclerView);
            page.setContentTop(contentTop);
            return page;
        }
        final FilteredSearchView page = new FilteredSearchView(this);
        page.setUiCallback(this);
        page.setChatPreviewDelegate(new SearchViewPager.ChatPreviewDelegate() {
            @Override
            public void startChatPreview(RecyclerListView listView, DialogCell cell) {}

            @Override
            public void move(float dy) {}

            @Override
            public void finish() {}
        });
        page.setFeedMode(filters[tab].filter instanceof TLRPC.TL_inputMessagesFilterGif);
        page.setBlurredBackgroundDrawableFactory(getBaseSimpleGlass().factory);
        page.setContentTop(contentTop);
        glassEngine.addScrolledView(page.recyclerListView);
        return page;
    }

    private boolean waitingForRecommendations;

    /** Loads the page from the beginning. */
    private void fillPage(int tab) {
        if (loaders[tab] != null) {
            loaders[tab].destroy();
            loaders[tab] = null;
        }
        waitingForRecommendations = isRecommendations() && !isHidden() && !getFeed().getRecommendations().isReady() && !getFeed().getRecommendations().isFailed();
        if (tab == TAB_STORIES) {
            ((StoriesPage) pages[tab]).load();
            return;
        }
        if (!waitingForRecommendations) {
            loaders[tab] = new FeedMediaLoader(currentAccount, themeId, filters[tab].filter);
        }
        ((FilteredSearchView) pages[tab]).showFeed(loaders[tab], filters[tab]);
    }

    private void setContentTop(float top) {
        contentTop = top;
        for (View page : pages) {
            if (page instanceof StoriesPage) {
                ((StoriesPage) page).setContentTop(top);
            } else if (page != null) {
                ((FilteredSearchView) page).setContentTop(top);
            }
        }
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return (pager == null || pager.getCurrentPosition() == 0 || event != null && event.getY() < contentTop - tabsContainer.getMeasuredHeight()) && super.isSwipeBackEnabled(event);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (fragmentView == null) {
            return;
        }
        if (updateTheme()) {
            updateHeader();
            checkOutdated();
        }
    }

    // the selected posts

    @Override
    public void goToMessage(MessageObject messageObject) {
        hideActionMode();
        presentFragment(SearchViewPager.createFragmentFromMessage(currentAccount, messageObject));
    }

    @Override
    public boolean actionModeShowing() {
        return simpleActionBar != null && simpleActionBar.isActionModeShowed();
    }

    @Override
    public void showActionMode() {
        if (!simpleActionBar.actionModeIsExist()) {
            final SimpleActionBarMenu actionMode = simpleActionBar.createActionMode();
            goToItem = actionMode.addItem(ITEM_GO_TO, R.drawable.msg_message);
            goToItem.setContentDescription(getString(R.string.AccDescrGoToMessage));
            actionMode.addItem(ITEM_FORWARD, R.drawable.msg_forward).setContentDescription(getString(R.string.Forward));
        }
        simpleActionBar.showActionMode();
    }

    private void hideActionMode() {
        if (!actionModeShowing()) {
            return;
        }
        simpleActionBar.hideActionMode();
        selected.clear();
        for (View page : pages) {
            if (page instanceof FilteredSearchView) {
                ((FilteredSearchView) page).update();
            }
        }
    }

    @Override
    public void toggleItemSelection(MessageObject message, View view, int a) {
        final FilteredSearchView.MessageHashId id = new FilteredSearchView.MessageHashId(message.getId(), message.getDialogId());
        if (selected.remove(id) == null) {
            if (selected.size() >= 100) {
                return;
            }
            selected.put(id, message);
        }
        if (selected.isEmpty()) {
            hideActionMode();
        } else {
            simpleActionBar.setActionModeCount(selected.size(), true);
            goToItem.setVisibility(selected.size() == 1 ? View.VISIBLE : View.GONE);
        }
        final boolean checked = selected.containsKey(id);
        if (view instanceof SharedDocumentCell) {
            ((SharedDocumentCell) view).setChecked(checked, true);
        } else if (view instanceof SharedPhotoVideoCell) {
            ((SharedPhotoVideoCell) view).setChecked(a, checked, true);
        } else if (view instanceof SharedLinkCell) {
            ((SharedLinkCell) view).setChecked(checked, true);
        } else if (view instanceof SharedAudioCell) {
            ((SharedAudioCell) view).setChecked(checked, true);
        } else if (view instanceof ContextLinkCell) {
            ((ContextLinkCell) view).setChecked(checked, true);
        }
    }

    @Override
    public boolean isSelected(FilteredSearchView.MessageHashId messageHashId) {
        return selected.containsKey(messageHashId);
    }

    @Override
    public int getFolderId() {
        return 0;
    }

    /** As from the search in all the chats, see {@link SearchViewPager#onActionBarItemClick}. */
    private void forwardSelected() {
        final ArrayList<MessageObject> messages = new ArrayList<>(selected.values());
        final Bundle args = new Bundle();
        args.putBoolean("onlySelect", true);
        args.putInt("dialogsType", DialogsActivity.DIALOGS_TYPE_FORWARD);
        final DialogsActivity fragment = new DialogsActivity(args);
        fragment.setForwardMessages(messages);
        fragment.setDelegate((fragment1, dids, message, param, notify, scheduleDate, scheduleRepeatPeriod, topicsFragment) -> {
            hideActionMode();
            if (dids.size() > 1 || dids.get(0).dialogId == getUserConfig().getClientUserId() || message != null) {
                for (int i = 0; i < dids.size(); i++) {
                    final long did = dids.get(i).dialogId;
                    if (message != null) {
                        getSendMessagesHelper().sendMessage(SendMessagesHelper.SendMessageParams.of(message.toString(), did, null, null, null, true, null, null, null, true, 0, 0, null, false));
                    }
                    getSendMessagesHelper().sendMessage(messages, did, fragment1.hideForwardSender(messages), fragment1.hideForwardCaption(messages), true, 0, 0);
                }
                fragment1.finishFragment();
            } else {
                final long did = dids.get(0).dialogId;
                final Bundle args1 = new Bundle();
                args1.putBoolean("scrollToTopOnResume", true);
                if (DialogObject.isEncryptedDialog(did)) {
                    args1.putInt("enc_id", DialogObject.getEncryptedChatId(did));
                } else {
                    if (DialogObject.isUserDialog(did)) {
                        args1.putLong("user_id", did);
                    } else {
                        args1.putLong("chat_id", -did);
                    }
                    if (!getMessagesController().checkCanOpenChat(args1, fragment1)) {
                        return true;
                    }
                }
                final ChatActivity chatActivity = new ChatActivity(args1);
                fragment1.presentFragment(chatActivity, true);
                chatActivity.showFieldPanelForForward(fragment1, messages);
            }
            return true;
        });
        presentFragment(fragment);
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (actionModeShowing()) {
            if (invoked) {
                hideActionMode();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    // the stories

    /** The active stories of the channels of the theme, new ones first. They can be from different channels, as the found ones. */
    private static class ThemeStoriesList extends StoriesController.SearchStoriesList {
        private final ArrayList<ArrayList<Integer>> days = new ArrayList<>();

        ThemeStoriesList(int currentAccount, ArrayList<TL_stories.StoryItem> stories) {
            super(currentAccount, null, "");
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
    }

    private class StoriesPage extends FrameLayout {
        private static final int COLUMNS = 3;

        final RecyclerListView recyclerView;
        private final FlickerLoadingView loadingView;
        private final StickerEmptyView emptyView;
        private final RecyclerListView.SelectionAdapter adapter;
        @Nullable
        private ThemeStoriesList stories;
        int generation;
        private int waiting;

        StoriesPage(Context context) {
            super(context);
            setClipChildren(false);
            setClipToPadding(false);

            loadingView = new FlickerLoadingView(context, resourceProvider) {
                @Override
                public int getColumnsCount() {
                    return COLUMNS;
                }
            };
            loadingView.setViewType(FlickerLoadingView.STORIES_TYPE);
            addView(loadingView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            recyclerView = new RecyclerListView(context, resourceProvider);
            recyclerView.setClipToPadding(false);
            recyclerView.setLayoutManager(new GridLayoutManager(context, COLUMNS));
            final SharedPhotoVideoCell2.SharedResources resources = new SharedPhotoVideoCell2.SharedResources(context, resourceProvider);
            recyclerView.setAdapter(adapter = new RecyclerListView.SelectionAdapter() {
                @Override
                public boolean isEnabled(RecyclerView.ViewHolder holder) {
                    return true;
                }

                @Override
                public int getItemCount() {
                    return stories == null ? 0 : stories.messageObjects.size();
                }

                @NonNull
                @Override
                public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                    final SharedPhotoVideoCell2 cell = new SharedPhotoVideoCell2(context, resources, currentAccount);
                    cell.setGradientView(loadingView);
                    cell.isStory = true;
                    cell.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    return new RecyclerListView.Holder(cell);
                }

                @Override
                public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
                    final SharedPhotoVideoCell2 cell = (SharedPhotoVideoCell2) holder.itemView;
                    cell.isSearchingHashtag = true; // with the name of the channel
                    cell.isFirst = position % COLUMNS == 0;
                    cell.isLast = position % COLUMNS == COLUMNS - 1;
                    cell.setMessageObject(stories.messageObjects.get(position), COLUMNS);
                }
            });
            recyclerView.setOnItemClickListener((view, position) -> {
                if (stories != null && position < stories.messageObjects.size()) {
                    getOrCreateStoryViewer().open(getContext(), stories.messageObjects.get(position).getId(), stories, StoriesListPlaceProvider.of(recyclerView));
                }
            });
            addView(recyclerView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

            emptyView = new StickerEmptyView(context, loadingView, StickerEmptyView.STICKER_TYPE_SEARCH, resourceProvider);
            emptyView.title.setText(getString(R.string.NoResult));
            emptyView.subtitle.setVisibility(GONE);
            addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            recyclerView.setHideIfEmpty(false); // the empty list takes the touches that scroll the header
            emptyView.showProgress(true, false);
            recyclerView.setEmptyView(emptyView);
        }

        void setContentTop(float top) {
            loadingView.setTranslationY(top);
            emptyView.linearLayout.setTranslationY(top / 2f);
        }

        void load() {
            final int loadGeneration = ++generation;
            final ArrayList<TL_stories.StoryItem> found = new ArrayList<>();
            if (stories == null) {
                emptyView.showProgress(true, false);
            }
            if (waitingForRecommendations) {
                return;
            }
            final ArrayList<Long> channels = new ArrayList<>();
            if (!isHidden()) {
                for (long dialogId : getFeed().getChannels(themeId)) {
                    final TLRPC.Chat chat = getMessagesController().getChat(-dialogId);
                    if (chat != null && chat.stories_max_id != null && !chat.stories_unavailable) {
                        channels.add(dialogId);
                    }
                }
            }
            waiting = channels.size();
            if (waiting == 0) {
                show(found);
                return;
            }
            for (long dialogId : channels) {
                final TL_stories.TL_stories_getPeerStories req = new TL_stories.TL_stories_getPeerStories();
                req.peer = getMessagesController().getInputPeer(dialogId);
                final int requestId = getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (loadGeneration != generation) {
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
                    if (--waiting == 0) {
                        show(found);
                    }
                }));
                getConnectionsManager().bindRequestToGuid(requestId, classGuid);
            }
        }

        private void show(ArrayList<TL_stories.StoryItem> found) {
            Collections.sort(found, (a, b) -> Integer.compare(b.date, a.date));
            stories = new ThemeStoriesList(currentAccount, found);
            emptyView.showProgress(false, true);
            adapter.notifyDataSetChanged();
        }
    }
}
