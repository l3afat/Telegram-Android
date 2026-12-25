package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.Intent;
import android.content.DialogInterface;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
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
import org.telegram.messenger.FeedController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleActionBarMenu;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.FilterTabsView;
import org.telegram.ui.Components.FlickerLoadingView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.Components.blur3.drawable.BlurredBackgroundDrawable;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.blur3.utils.Blur3Utils;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.source.GlassSourceRenderNode;

import java.util.ArrayList;
import java.util.HashSet;

/**
 * The "Feed" page of the main screen: the header, the tabs with the folders of the feed and the search. The posts of the
 * open folder are a {@link ChatActivity} in the feed mode.
 */
public class FeedActivity extends BaseFragment implements MainTabsActivity.TabFragmentDelegate, NotificationCenter.NotificationCenterDelegate {

    private static final int ITEM_SEARCH = 1;
    private static final int ITEM_OPTIONS = 2;
    private static final int ITEM_FOLDERS = 3;
    private static final int ITEM_DONE = 4;

    private static final int TABS_VIEW_HEIGHT_DP = FilterTabsView.TABS_HEIGHT_DP + 14;
    /** How much of the feed's top is covered by the tabs, under the header. */
    private static final int TABS_FEED_HEIGHT_DP = 40;

    private FrameLayout chatsLayout;
    private FolderTabsView tabsView;
    private FeedStoriesView storiesView;
    private LinearLayout emptyLayout;
    private FiltersSetupActivity.HintInnerCell emptyHint;
    private ButtonWithCounterView emptyButton;
    private ItemOptions folderOptions;

    private FrameLayout searchLayout;
    private RecyclerListView searchListView;
    private SearchAdapter searchAdapter;
    private StickerEmptyView searchEmptyView;
    private FlickerLoadingView searchLoadingView;
    private FeedSearch search;
    private boolean searching;

    /** The open folder and, while the page changes, the previous one. */
    private ChatActivity chat;
    private ChatActivity previousChat;
    private boolean chatIsNext;
    private ArrayList<Long> chatChannels = new ArrayList<>();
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
        getNotificationCenter().addWeakObserver(this, NotificationCenter.feedUnreadUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.storiesUpdated);
        getNotificationCenter().addWeakObserver(this, NotificationCenter.storiesReadUpdated);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedUnreadUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.dialogsNeedReload);
        getNotificationCenter().removeObserver(this, NotificationCenter.storiesUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.storiesReadUpdated);
        search.cancel();
        closeChats();
        Bulletin.removeDelegate(this);
        super.onFragmentDestroy();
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
        setHasOwnBackground(true);
        searching = false;
        search.cancel();

        final FrameLayout root = new FrameLayout(context) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                checkPositions();
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        fragmentView = root;
        ThemeBind.backgroundColor(root, Theme.key_windowBackgroundWhite, resourceProvider);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            lastInsets = insets;
            dispatchInsets(chat);
            dispatchInsets(previousChat);
            checkPositions();
            return WindowInsetsCompat.CONSUMED;
        });

        chatsLayout = new FrameLayout(context);
        root.addView(chatsLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        createEmptyLayout(context, root);
        createSearchLayout(context, root);
        createHeader(context, root);
        createTabs(context, root);

        getBaseSimpleGlass().setCapture(this::captureContent);

        Bulletin.addDelegate(this, new Bulletin.Delegate() {
            @Override
            public int getBottomOffset(int tag) {
                return getNavigationBarHeight() + dp(DialogsActivity.MAIN_TABS_HEIGHT + DialogsActivity.MAIN_TABS_MARGIN);
            }
        });

        updateTabs(false);
        openFolder(false, false);
        return fragmentView;
    }

    // the header

    private void createHeader(Context context, FrameLayout root) {
        simpleActionBar.setTitle(LocaleController.getString(R.string.FeedTitle));
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == ITEM_FOLDERS) {
                    presentFragment(FiltersSetupActivity.ofFeed());
                } else if (id == ITEM_DONE) {
                    setTabsEditing(false);
                }
            }
        });
        final SimpleActionBarMenu menu = simpleActionBar.createMenu();
        final ActionBarMenuItem searchItem = menu.addItem(ITEM_SEARCH, R.drawable.outline_header_search).setIsSearchField(true).setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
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
                    search.search(getOpenedChannels(), editText.getText().toString().trim());
                }
            }
        });
        searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search));
        searchItem.setContentDescription(LocaleController.getString(R.string.Search));
        final ActionBarMenuItem optionsItem = menu.addItem(ITEM_OPTIONS, R.drawable.ic_ab_other);
        optionsItem.setContentDescription(LocaleController.getString(R.string.AccDescrMoreOptions));
        optionsItem.addSubItem(ITEM_FOLDERS, R.drawable.msg_edit, LocaleController.getString(R.string.FilterEditAll));

        storiesView = new FeedStoriesView(context, this);
        simpleActionBar.addView(storiesView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT | Gravity.TOP, 14, 0, 0, 0));

        getBaseSimpleGlass().setViews(root, simpleActionBar, resourceProvider);
        // the content fades out under the header by itself
        simpleActionBar.setBackground(null);
    }

    private void updateStories() {
        if (storiesView == null) {
            return;
        }
        storiesView.setChannels(getOpenedChannels());
        final int width = storiesView.getStoriesWidth();
        simpleActionBar.setTitleMinSideInset(width > 0 ? width + dp(14 + 8) : 0);
        if (searching) {
            storiesView.setVisibility(View.GONE);
        }
    }

    private void checkPositions() {
        if (tabsView == null) {
            return;
        }
        final int tabsTop = BaseFragmentSimpleGlass.getPillGlassTop(AndroidUtilities.statusBarHeight) - dp(7);
        setMargins(tabsView, tabsTop, 0);
        final int header = AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight();
        final int bottom = Math.max(getNavigationBarHeight(), getKeyboardHeight());
        if (searchListView.getPaddingTop() != header || searchListView.getPaddingBottom() != bottom) {
            searchListView.setPadding(0, header, 0, bottom);
        }
        setMargins(searchEmptyView, header, bottom);
        emptyLayout.setPadding(0, header + (hasTabs() ? dp(TABS_FEED_HEIGHT_DP) : 0), 0, getNavigationBarHeight() + dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS));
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
        final FrameLayout root = (FrameLayout) fragmentView;
        if (searching) {
            canvas.drawColor(getThemedColor(Theme.key_windowBackgroundWhite));
            Blur3Utils.captureRelativeParent(searchListView, canvas, position, searchListView, root);
            return;
        }
        if (chat == null && previousChat == null) {
            canvas.drawColor(getThemedColor(Theme.key_windowBackgroundWhite));
            return;
        }
        captureChat(canvas, position, previousChat);
        captureChat(canvas, position, chat);
    }

    private final RectF capturePosition = new RectF();

    private void captureChat(Canvas canvas, RectF position, ChatActivity chat) {
        if (chat == null || chat.getFragmentView() == null) {
            return;
        }
        final float x = chat.getFragmentView().getTranslationX();
        capturePosition.set(position);
        capturePosition.offset(-x, 0);
        if (!capturePosition.intersect(0, capturePosition.top, chatsLayout.getWidth(), capturePosition.bottom)) {
            return;
        }
        canvas.save();
        canvas.translate(x, 0);
        canvas.clipRect(capturePosition);
        chat.drawFeed(canvas, capturePosition);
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

    /** The header with the actions for the selected posts belongs to the chat, it is under this one. */
    private void checkHeaderVisibility() {
        if (simpleActionBar == null || tabsView == null) {
            return;
        }
        final float alpha = 1f - actionModeFactor;
        simpleActionBar.setAlpha(alpha);
        simpleActionBar.setVisibility(alpha > 0 ? View.VISIBLE : View.INVISIBLE);
        tabsView.setVisibility(hasTabs() && !searching ? View.VISIBLE : View.GONE);
        for (BaseFragment fragment : getParentLayout() != null ? getParentLayout().getFragmentStack() : new ArrayList<BaseFragment>()) {
            if (fragment instanceof MainTabsActivity && ((MainTabsActivity) fragment).getCurrentVisibleFragment() == this) {
                ((MainTabsActivity) fragment).setTabsVisibleByTab(actionModeFactor == 0 && !searching);
            }
        }
    }

    // the folders

    private class FolderTabsView extends FilterTabsView {
        FolderTabsView(Context context) {
            super(context, FeedActivity.this.resourceProvider);
            setSpreadTabs(true);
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

    private void createTabs(Context context, FrameLayout root) {
        tabsView = new FolderTabsView(context);
        tabsView.setDelegate(new FilterTabsView.FilterTabsViewDelegate() {
            @Override
            public void onPageSelected(FilterTabsView.Tab tab, boolean forward) {
                final MessagesController.DialogFilter folder = getFolderByTab(tab.id);
                if (folder == null || folder.id == getFeed().getOpenedFolderId()) {
                    return;
                }
                getFeed().setOpenedFolderId(folder.id);
                openFolder(true, forward);
            }

            @Override
            public void onPageScrolled(float progress) {
                setPageProgress(progress);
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
        final BlurredBackgroundDrawable background = getBaseSimpleGlass().factory.create(tabsView, BlurredBackgroundProviderImpl.topPanelTabs(resourceProvider));
        background.setRadius(dp(18));
        background.setPadding(dp(6.666f));
        tabsView.setPadding(0, dp(7), 0, dp(7));
        tabsView.setBlurredBackground(background);
        root.addView(tabsView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, TABS_VIEW_HEIGHT_DP, Gravity.TOP, 4, 0, 4, 0));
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
            tabsView.stopAnimatingIndicator();
            setPageProgress(1f);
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
        checkHeaderVisibility();
    }

    private void setTabsEditing(boolean editing) {
        tabsView.setIsEditing(editing);
        if (editing) {
            simpleActionBar.createDoneButton(ITEM_DONE, LocaleController.getString(R.string.Done)).setActive(true, false);
        } else {
            simpleActionBar.removeDoneButton();
        }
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
        final ArrayList<Long> channels = getFeed().getChannels(folder.id);
        boolean allMuted = true;
        for (long dialogId : channels) {
            if (!getMessagesController().isDialogMuted(dialogId, 0)) {
                allMuted = false;
                break;
            }
        }
        final boolean muteAll = !allMuted;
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
            .addIf(!channels.isEmpty(), muteAll ? R.drawable.msg_mute : R.drawable.msg_unmute, LocaleController.getString(muteAll ? R.string.FilterMuteAll : R.string.FilterUnmuteAll), () -> {
                for (long dialogId : channels) {
                    getNotificationsController().setDialogNotificationsSettings(dialogId, 0, muteAll ? NotificationsController.SETTING_MUTE_FOREVER : NotificationsController.SETTING_MUTE_UNMUTE);
                }
                BulletinFactory.createMuteBulletin(this, muteAll, channels.size(), null).show();
            })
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

    /** Shows the open folder of {@link FeedController}. */
    private void openFolder(boolean animated, boolean forward) {
        if (fragmentView == null || getParentLayout() == null) {
            return;
        }
        closeChat(previousChat);
        previousChat = null;

        final int folderId = getFeed().getOpenedFolderId();
        final ArrayList<Long> channels = getFeed().getChannels(folderId);
        final ChatActivity oldChat = chat;
        if (oldChat != null) {
            // before the next one is shown: it saves the place where the user stopped
            pauseChat(oldChat);
        }
        chat = null;
        chatChannels = channels;
        if (!channels.isEmpty()) {
            chat = createChat(folderId, channels);
        }
        if (animated && oldChat != null) {
            previousChat = oldChat;
            chatIsNext = forward;
            setPageProgress(0f);
        } else {
            closeChat(oldChat);
        }
        actionModeFactor = 0;
        checkHeaderVisibility();
        updateEmptyLayout();
        updateStories();
    }

    @Nullable
    private ChatActivity createChat(int folderId, ArrayList<Long> channels) {
        final Bundle args = new Bundle();
        args.putLong("chat_id", -channels.get(0));
        args.putInt("feed_folder", folderId);
        final ChatActivity newChat = new ChatActivity(args);
        if (!newChat.onFragmentCreate()) {
            return null;
        }
        newChat.setFeedDelegate(factor -> {
            if (newChat == chat && actionModeFactor != factor) {
                actionModeFactor = factor;
                checkHeaderVisibility();
            }
        });
        newChat.setParentLayout(getParentLayout());
        final View view = newChat.performCreateView(getContext());
        AndroidUtilities.removeFromParent(view);
        chatsLayout.addView(view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        newChat.setFeedTabsHeight(dp(TABS_FEED_HEIGHT_DP));
        newChat.openFeedInstantly();
        glassEngine.addScrolledView(newChat.getChatListView());
        dispatchInsets(newChat);
        if (resumed) {
            newChat.onResume();
        }
        if (fullyVisible) {
            newChat.onBecomeFullyVisible();
        }
        return newChat;
    }

    private void dispatchInsets(@Nullable ChatActivity chat) {
        if (chat != null && chat.getFragmentView() != null && lastInsets != null) {
            ViewCompat.dispatchApplyWindowInsets(chat.getFragmentView(), lastInsets);
        }
    }

    private final HashSet<ChatActivity> pausedChats = new HashSet<>();

    private void pauseChat(ChatActivity chat) {
        if (!pausedChats.add(chat)) {
            return;
        }
        if (fullyVisible) {
            chat.onBecomeFullyHidden();
        }
        if (resumed) {
            chat.onPause();
        }
    }

    private void closeChat(@Nullable ChatActivity chat) {
        if (chat == null) {
            return;
        }
        pauseChat(chat);
        pausedChats.remove(chat);
        chat.setFeedDelegate(null);
        AndroidUtilities.removeFromParent(chat.getFragmentView());
        chat.onFragmentDestroy();
        chat.setParentLayout(null);
    }

    private void closeChats() {
        closeChat(previousChat);
        previousChat = null;
        closeChat(chat);
        chat = null;
    }

    private void setPageProgress(float progress) {
        if (previousChat == null) {
            return;
        }
        progress = MathUtils.clamp(progress, 0f, 1f);
        final float width = chatsLayout.getWidth() * (chatIsNext ? 1 : -1);
        previousChat.getFragmentView().setTranslationX(-width * progress);
        if (chat != null) {
            chat.getFragmentView().setTranslationX(width * (1f - progress));
        } else {
            emptyLayout.setTranslationX(width * (1f - progress));
        }
        if (progress >= 1f) {
            closeChat(previousChat);
            previousChat = null;
            emptyLayout.setTranslationX(0);
        }
        fragmentView.invalidate();
    }

    /** The channels of the open folder have changed. */
    private void checkChannels() {
        if (fragmentView == null) {
            return;
        }
        final int folderId = getFeed().getOpenedFolderId();
        final ArrayList<Long> channels = getFeed().getChannels(folderId);
        final boolean sameFolder = chat == null || chat.getFeedFolderId() == folderId;
        if (!sameFolder || !new HashSet<>(channels).equals(new HashSet<>(chatChannels))) {
            openFolder(false, false);
        } else {
            updateEmptyLayout();
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.feedFoldersUpdated) {
            updateTabs(true);
            checkChannels();
        } else if (id == NotificationCenter.feedUnreadUpdated) {
            if (tabsView != null) {
                tabsView.checkTabsCounter();
            }
        } else if (id == NotificationCenter.dialogsNeedReload) {
            checkChannels();
        } else if (id == NotificationCenter.storiesUpdated || id == NotificationCenter.storiesReadUpdated) {
            updateStories();
        }
    }

    // nothing to show yet

    private void createEmptyLayout(Context context, FrameLayout root) {
        emptyLayout = new LinearLayout(context);
        emptyLayout.setOrientation(LinearLayout.VERTICAL);
        emptyLayout.setGravity(Gravity.CENTER);
        emptyHint = new FiltersSetupActivity.HintInnerCell(context, R.raw.filters, null);
        emptyLayout.addView(emptyHint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        emptyButton = new ButtonWithCounterView(context, resourceProvider);
        emptyButton.setRound();
        emptyButton.setOnClickListener(v -> presentFragment(FilterCreateActivity.ofFeed(getFeed().getFolder(getFeed().getOpenedFolderId()), null)));
        emptyLayout.addView(emptyButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 40, 0, 40, 0));
        root.addView(emptyLayout, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    private void updateEmptyLayout() {
        emptyLayout.setVisibility(chat == null ? View.VISIBLE : View.GONE);
        emptyHint.setText(LocaleController.getString(hasTabs() ? R.string.FeedNoChannels : R.string.FeedNoFolders));
        emptyButton.setText(LocaleController.getString(hasTabs() ? R.string.FeedAddChannels : R.string.CreateNewFilter), false);
        emptyLayout.requestLayout();
    }

    // the search in the open folder

    private void createSearchLayout(Context context, FrameLayout root) {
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
            simpleActionBar.closeSearchField();
            if (chat != null) {
                chat.scrollFeedToPost(messageObject);
            }
        });
        searchListView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    AndroidUtilities.hideKeyboard(simpleActionBar.getSearchField());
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
        searchLayout.addView(new SearchFade(context), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));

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
        updateStories();
        checkHeaderVisibility();
        searchLayout.animate().cancel();
        searchLayout.setVisibility(View.VISIBLE);
        if (value) {
            searchLayout.setAlpha(0f);
        }
        searchLayout.animate().alpha(value ? 1f : 0f).setDuration(180).withEndAction(() -> {
            if (!searching) {
                searchLayout.setVisibility(View.GONE);
            }
        }).start();
        fragmentView.invalidate();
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

    /** The results fade out under the header. */
    private class SearchFade extends View {
        private final Paint paint = new Paint();
        private int color, height;

        SearchFade(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight());
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final int newColor = getThemedColor(Theme.key_windowBackgroundWhite);
            if (paint.getShader() == null || color != newColor || height != getHeight()) {
                color = newColor;
                height = getHeight();
                paint.setShader(new LinearGradient(0, height - dp(56), 0, height, ColorUtils.setAlphaComponent(color, 0xD0), ColorUtils.setAlphaComponent(color, 0), Shader.TileMode.CLAMP));
            }
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
        }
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
        if (fragmentView == null || searching || actionModeFactor > 0 || tabsView.isEditing()) {
            return false;
        }
        if (chat == null) {
            return true;
        }
        final int[] location = new int[2];
        fragmentView.getLocationOnScreen(location);
        final float y = ev.getRawY() - location[1];
        // the feed swipes its posts to reply, as any chat; the main tabs change from the header
        if (y < tabsView.getTop() || !hasTabs() && y < simpleActionBar.getBottom()) {
            return true;
        }
        return y < tabsView.getBottom() && !tabsView.getListView().canScrollHorizontally(forward ? 1 : -1);
    }

    @Override
    public void onParentScrollToTop() {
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
            checkChannels();
            updateStories();
            // a chat created above is already resumed
            if (chat != null && chat.isPaused()) {
                chat.onResume();
            }
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (resumed) {
            if (chat != null) {
                chat.onPause();
            }
            resumed = false;
        }
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        if (!fullyVisible) {
            fullyVisible = true;
            if (chat != null) {
                chat.onBecomeFullyVisible();
            }
        }
    }

    @Override
    public void onBecomeFullyHidden() {
        super.onBecomeFullyHidden();
        if (fullyVisible) {
            if (chat != null) {
                chat.onBecomeFullyHidden();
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
        closeChats();
        chatsLayout = null;
        super.clearViews();
        tabsView = null;
        storiesView = null;
        searchAdapter = null;
        shownFolders.clear();
    }

    @Override
    public boolean isLightStatusBar() {
        return chat != null && !searching ? chat.isLightStatusBar() : super.isLightStatusBar();
    }

    @Override
    public void onRequestPermissionsResultFragment(int requestCode, String[] permissions, int[] grantResults) {
        if (chat != null) {
            chat.onRequestPermissionsResultFragment(requestCode, permissions, grantResults);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (chat != null) {
            chat.onActivityResultFragment(requestCode, resultCode, data);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (chat != null) {
            chat.onConfigurationChanged(newConfig);
        }
    }

    @Override
    public void onThemeColorsChanged() {
        super.onThemeColorsChanged();
        if (chat != null) {
            chat.onThemeColorsChanged();
        }
    }

    @Override
    public void addThemeColorKeys(HashSet<Integer> keys) {
        super.addThemeColorKeys(keys);
        if (chat != null) {
            chat.addThemeColorKeys(keys);
        }
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        return chat != null ? chat.getThemeDescriptions() : super.getThemeDescriptions();
    }
}
