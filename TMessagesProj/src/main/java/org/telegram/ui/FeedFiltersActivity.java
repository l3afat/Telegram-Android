package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.NotificationsCheckCell;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SeekBarView;
import org.telegram.ui.Components.AlertsCreator.ThemedCursorEditText;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;
import org.telegram.ui.web.WebBrowserSettings;

import java.util.ArrayList;
import java.util.HashSet;

/**
 * Filters of the feed: all of them ({@link #ofFeed}), those of a folder ({@link #ofFolder}), or one filter with its settings.
 * Made of the same parts as the settings of notifications and of the in-app browser.
 */
public class FeedFiltersActivity extends UniversalFragment {

    private static final int TYPE_LIST = -1;

    private static final int ID_OWN = 1;
    private static final int ID_ENABLED = 2;
    private static final int ID_ADD_EXCEPTIONS = 3;
    private static final int ID_ADD_TEXT = 4;
    private static final int ID_WORD = 5;
    private static final int ID_MEDIA = 6;
    private static final int ID_FILTER = 10;
    private static final int ID_MEDIA_KIND = 20;
    private static final int ID_FOLDER = 100;

    private final int folderId;
    private final int type;
    private Drawable addIcon;
    private boolean mediaCollapsed;

    private static final int[] MEDIA_NAMES = {
        R.string.FeedMediaPhotos, R.string.FeedMediaVideos, R.string.FeedMediaGifs, R.string.FeedMediaVoice, R.string.FeedMediaRound,
        R.string.FeedMediaMusic, R.string.FeedMediaFiles, R.string.FeedMediaStickers, R.string.FeedMediaPolls
    };

    public static FeedFiltersActivity ofFeed() {
        return new FeedFiltersActivity(FeedFilters.COMMON, TYPE_LIST);
    }

    public static FeedFiltersActivity ofFolder(int folderId) {
        return new FeedFiltersActivity(folderId, TYPE_LIST);
    }

    private FeedFiltersActivity(int folderId, int type) {
        this.folderId = folderId;
        this.type = type;
    }

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
    }

    private FeedFilters getFilters() {
        return getFeed().getFilters();
    }

    private FeedFilters.Rule getRule() {
        return getFilters().getRule(folderId, type);
    }

    private void edit(FeedFilters.Editor editor) {
        getFilters().edit(folderId, type, editor);
        listView.adapter.update(true);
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
        final Drawable circle = context.getResources().getDrawable(R.drawable.poll_add_circle).mutate();
        final Drawable plus = context.getResources().getDrawable(R.drawable.poll_add_plus).mutate();
        circle.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_switchTrackChecked), PorterDuff.Mode.MULTIPLY));
        plus.setColorFilter(new PorterDuffColorFilter(getThemedColor(Theme.key_checkboxCheck), PorterDuff.Mode.MULTIPLY));
        addIcon = new CombinedDrawable(circle, plus) {
            { translateX = dp(2); }

            @Override
            public void setColorFilter(android.graphics.ColorFilter colorFilter) {}
        };
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }

    @Override
    protected CharSequence getTitle() {
        return getString(type == TYPE_LIST ? R.string.FeedFilters : getFilterName(type));
    }

    private static int getFilterName(int type) {
        switch (type) {
            case FeedFilters.REPOSTS:
                return R.string.FeedFilterReposts;
            case FeedFilters.LINKS:
                return R.string.FeedFilterLinks;
            case FeedFilters.MEDIA:
                return R.string.FeedFilterMedia;
            case FeedFilters.BUTTONS:
                return R.string.FeedFilterButtons;
            default:
                return R.string.FeedFilterWords;
        }
    }

    private static int getFilterInfo(int type) {
        switch (type) {
            case FeedFilters.REPOSTS:
                return R.string.FeedFilterRepostsInfo;
            case FeedFilters.LINKS:
                return R.string.FeedFilterLinksInfo;
            case FeedFilters.MEDIA:
                return R.string.FeedFilterMediaInfo;
            case FeedFilters.BUTTONS:
                return R.string.FeedFilterButtonsInfo;
            default:
                return R.string.FeedFilterWordsInfo;
        }
    }

    /** What the filters do, in one line. */
    public static CharSequence getSummary(FeedFilters filters, int folderId) {
        final ArrayList<String> parts = new ArrayList<>();
        final HashSet<Long> exceptions = new HashSet<>();
        final int[] order = {FeedFilters.REPOSTS, FeedFilters.LINKS, FeedFilters.MEDIA, FeedFilters.BUTTONS, FeedFilters.WORDS};
        for (int type : order) {
            final FeedFilters.Rule rule = filters.getRule(folderId, type);
            if (!rule.enabled) {
                continue;
            }
            exceptions.addAll(rule.exceptions);
            if (type == FeedFilters.REPOSTS) {
                parts.add(getString(R.string.FeedFiltersNoReposts));
            } else if (type == FeedFilters.LINKS) {
                final int count = rule.maxLinks;
                parts.add(count == 0 ? getString(R.string.FeedFiltersNoLinks) :
                        formatString(count % 10 == 1 && count % 100 != 11 ? R.string.FeedFiltersOneLink : R.string.FeedFiltersManyLinks, count));
            } else if (type == FeedFilters.MEDIA) {
                parts.add(formatString(R.string.FeedFiltersMedia, getMediaCount(rule)));
            } else if (type == FeedFilters.BUTTONS) {
                parts.add(getString(R.string.FeedFiltersNoButtons));
            } else {
                parts.add(formatString(R.string.FeedFilterWordsValue, rule.list.size()));
            }
        }
        if (parts.isEmpty()) {
            return getString(R.string.FeedFiltersOff);
        }
        if (!exceptions.isEmpty()) {
            parts.add(formatPluralString("Exception", exceptions.size()));
        }
        final String summary = TextUtils.join(", ", parts);
        return summary.substring(0, 1).toUpperCase() + summary.substring(1);
    }

    // rows

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (type != TYPE_LIST) {
            fillFilter(items);
        } else if (folderId == FeedFilters.COMMON) {
            items.add(UItem.asHeader(getString(R.string.FeedFiltersCommon)));
            fillFilters(items);
            items.add(UItem.asShadow(getString(R.string.FeedFiltersInfo)));
            final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
            if (!folders.isEmpty()) {
                items.add(UItem.asHeader(getString(R.string.FeedThemes)));
                for (int i = 0; i < folders.size(); i++) {
                    final MessagesController.DialogFilter folder = folders.get(i);
                    items.add(UItem.asSettingsCell(ID_FOLDER + i, folder.name, getString(getFilters().hasOwnRules(folder.id) ? R.string.FeedFiltersFolderOwn : R.string.FeedFiltersFolderCommon)));
                }
                items.add(UItem.asShadow(getString(R.string.FeedFiltersFoldersInfo)));
            }
        } else {
            final boolean own = getFilters().hasOwnRules(folderId);
            items.add(UItem.asCheck(ID_OWN, getString(R.string.FeedFiltersOwn)).setChecked(own));
            items.add(UItem.asShadow(getString(R.string.FeedFiltersOwnInfo)));
            if (own) {
                fillFilters(items);
                items.add(UItem.asShadow(getString(R.string.FeedFiltersInfo)));
            }
        }
    }

    private void fillFilters(ArrayList<UItem> items) {
        for (int i = 0; i < FeedFilters.COUNT; i++) {
            final FeedFilters.Rule rule = getFilters().getRule(folderId, i);
            final StringBuilder info = new StringBuilder(getString(rule.enabled ? R.string.NotificationsOn : R.string.NotificationsOff));
            if (i == FeedFilters.LINKS) {
                info.append(", ").append(formatString(R.string.FeedFilterLinksValue, rule.maxLinks));
            } else if (i == FeedFilters.WORDS) {
                info.append(", ").append(formatString(R.string.FeedFilterWordsValue, rule.list.size()));
            } else if (i == FeedFilters.MEDIA && rule.enabled) {
                info.append(", ").append(getMediaCount(rule));
            }
            if (!rule.exceptions.isEmpty()) {
                info.append(", ").append(formatPluralString("Exception", rule.exceptions.size()));
            }
            items.add(UItem.asButtonCheck(ID_FILTER + i, getString(getFilterName(i)), info).setChecked(rule.enabled));
        }
    }

    private void fillFilter(ArrayList<UItem> items) {
        final FeedFilters.Rule rule = getRule();
        if (type == FeedFilters.MEDIA) {
            // the row of the rights of an administrator
            items.add(UItem.asExpandableSwitch(ID_MEDIA, getString(getFilterName(type)), getMediaCount(rule))
                .setChecked(rule.enabled)
                .setCollapsed(mediaCollapsed)
                .setClickCallback(v -> {
                    if (!getRule().enabled) {
                        mediaCollapsed = false;
                    }
                    edit(r -> r.enabled = !r.enabled);
                }));
            for (int i = 0; i < MEDIA_NAMES.length && !mediaCollapsed; i++) {
                items.add(UItem.asRoundCheckbox(ID_MEDIA_KIND + i, getString(MEDIA_NAMES[i])).setChecked(rule.enabled && (rule.media & 1 << i) != 0).pad());
            }
        } else {
            items.add(UItem.asCheck(ID_ENABLED, getString(getFilterName(type))).setChecked(rule.enabled));
        }
        items.add(UItem.asShadow(getString(getFilterInfo(type))));

        if (type == FeedFilters.LINKS) {
            items.add(UItem.asHeader(getString(R.string.FeedFilterLinksCount)));
            items.add(SliderCell.Factory.as(rule.maxLinks, FeedFilters.MAX_LINKS_LIMIT, value -> {
                if (getRule().maxLinks != value) {
                    getFilters().edit(folderId, type, r -> r.maxLinks = value);
                }
            }));
            items.add(UItem.asShadow(getString(R.string.FeedFilterLinksCountInfo)));

            items.add(UItem.asHeader(getString(R.string.FeedFilterSites)));
            items.add(UItem.asButton(ID_ADD_TEXT, addIcon, getString(R.string.FeedFilterAddSite)).accent());
            for (String site : rule.list) {
                items.add(WebBrowserSettings.WebsiteView.Factory.as(site, null, 0));
            }
            items.add(UItem.asShadow(getString(R.string.FeedFilterSitesInfo)));
        } else if (type == FeedFilters.WORDS) {
            items.add(UItem.asHeader(getString(R.string.FeedFilterWordsList)));
            items.add(UItem.asButton(ID_ADD_TEXT, addIcon, getString(R.string.FeedFilterAddWord)).accent());
            for (String word : rule.list) {
                items.add(UItem.asButton(ID_WORD, word));
            }
            items.add(UItem.asShadow(getString(R.string.FeedFilterWordsListInfo)));
        }

        if (folderId == FeedRecommendations.FOLDER_ID) {
            return; // its channels are not chosen by the user
        }
        items.add(UItem.asHeader(getString(R.string.NotificationsExceptions)));
        items.add(UItem.asButton(ID_ADD_EXCEPTIONS, addIcon, getString(R.string.FeedAddChannels)).accent());
        for (long dialogId : rule.exceptions) {
            items.add(UItem.asFilterChat(true, dialogId));
        }
        items.add(UItem.asShadow(getString(R.string.FeedFilterExceptionsInfo)));
    }

    private static String getMediaCount(FeedFilters.Rule rule) {
        return (rule.enabled ? Integer.bitCount(rule.media) : 0) + "/" + MEDIA_NAMES.length;
    }

    private void switchMediaKind(int kind) {
        edit(rule -> {
            if (!rule.enabled) {
                rule.enabled = true;
                rule.media = kind;
            } else if (rule.media == kind) {
                // the last one: the filter goes off, and has them all when it is turned on again
                rule.enabled = false;
                rule.media = FeedFilters.MEDIA_ALL;
            } else {
                rule.media ^= kind;
            }
        });
    }

    // clicks

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_OWN) {
            getFilters().setOwnRules(folderId, !getFilters().hasOwnRules(folderId));
            listView.adapter.update(true);
        } else if (item.id == ID_ENABLED) {
            edit(rule -> rule.enabled = !rule.enabled);
        } else if (item.id == ID_MEDIA) {
            mediaCollapsed = !mediaCollapsed;
            listView.adapter.update(true);
        } else if (item.id >= ID_MEDIA_KIND && item.id < ID_MEDIA_KIND + MEDIA_NAMES.length) {
            switchMediaKind(1 << (item.id - ID_MEDIA_KIND));
        } else if (item.id == ID_ADD_EXCEPTIONS) {
            chooseExceptions();
        } else if (item.id == ID_ADD_TEXT) {
            showAddText();
        } else if (item.id == ID_WORD) {
            showRemove(view, rule -> rule.list.remove(item.text.toString()));
        } else if (item.instanceOf(WebBrowserSettings.WebsiteView.Factory.class)) {
            showRemove(view, rule -> rule.list.remove(item.text.toString()));
        } else if (item.viewType == UniversalAdapter.VIEW_TYPE_FILTER_CHAT) {
            showRemove(view, rule -> rule.exceptions.remove(item.dialogId));
        } else if (item.id >= ID_FOLDER) {
            final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
            if (item.id - ID_FOLDER < folders.size()) {
                presentFragment(ofFolder(folders.get(item.id - ID_FOLDER).id));
            }
        } else if (item.id >= ID_FILTER && item.id < ID_FILTER + FeedFilters.COUNT) {
            final int filter = item.id - ID_FILTER;
            // the switch and the row itself are separate, as in the settings of notifications
            if (view instanceof NotificationsCheckCell && (LocaleController.isRTL ? x <= dp(76) : x >= view.getMeasuredWidth() - dp(76))) {
                getFilters().edit(folderId, filter, rule -> rule.enabled = !rule.enabled);
                ((NotificationsCheckCell) view).setChecked(getFilters().getRule(folderId, filter).enabled);
                listView.adapter.update(true);
            } else {
                presentFragment(new FeedFiltersActivity(folderId, filter));
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    /** The slider of the message corners from the settings of the chats: the value is on the right. */
    @SuppressLint("ViewConstructor")
    private static class SliderCell extends FrameLayout implements Theme.Colorable {
        private final SeekBarView seekBar;
        private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Theme.ResourcesProvider resourcesProvider;
        private int value;
        private int max = 1;
        private Utilities.Callback<Integer> whenChosen;

        SliderCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setWillNotDraw(false);
            textPaint.setTextSize(dp(16));
            seekBar = new SeekBarView(context, resourcesProvider);
            seekBar.setReportChanges(true);
            seekBar.setDelegate(new SeekBarView.SeekBarViewDelegate() {
                @Override
                public void onSeekBarDrag(boolean stop, float progress) {
                    value = Math.round(max * progress);
                    invalidate();
                    // the posts are filtered again only when the finger is up
                    if (stop && whenChosen != null) {
                        whenChosen.run(value);
                    }
                }

                @Override
                public void onSeekBarPressed(boolean pressed) {
                    if (!pressed && whenChosen != null) {
                        whenChosen.run(value);
                    }
                }

                @Override
                public CharSequence getContentDescription() {
                    return String.valueOf(value);
                }

                @Override
                public int getStepsCount() {
                    return max;
                }
            });
            seekBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(seekBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 38, Gravity.LEFT | Gravity.TOP, 5, 5, 39, 0));
            updateColors();
        }

        void set(int value, int max, Utilities.Callback<Integer> whenChosen) {
            this.value = value;
            this.max = max;
            this.whenChosen = whenChosen;
            seekBar.setSeparatorsCount(max + 1);
            seekBar.setProgress(value / (float) max);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            textPaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, resourcesProvider));
            canvas.drawText(Integer.toString(value), getMeasuredWidth() - dp(39), dp(28), textPaint);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), heightMeasureSpec);
            seekBar.setProgress(value / (float) max);
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            seekBar.getSeekBarAccessibilityDelegate().onInitializeAccessibilityNodeInfoInternal(this, info);
        }

        @Override
        public boolean performAccessibilityAction(int action, Bundle arguments) {
            return super.performAccessibilityAction(action, arguments) || seekBar.getSeekBarAccessibilityDelegate().performAccessibilityActionInternal(this, action, arguments);
        }

        @Override
        public void updateColors() {
            seekBar.setOuterColor(Theme.getColor(Theme.key_player_progress, resourcesProvider));
            invalidate();
        }

        @Override
        public void addColorKeys(HashSet<Integer> colors) {
            colors.add(Theme.key_player_progress);
        }

        static class Factory extends UItem.UItemFactory<SliderCell> {
            static { setup(new Factory()); }

            @Override
            public SliderCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new SliderCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((SliderCell) view).set(item.intValue, (int) item.longValue, item.intCallback);
            }

            @Override
            public boolean isClickable() {
                return false;
            }

            static UItem as(int value, int max, Utilities.Callback<Integer> whenChosen) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.intValue = value;
                item.longValue = max;
                item.intCallback = whenChosen;
                return item;
            }
        }
    }

    private void showRemove(View view, FeedFilters.Editor remove) {
        ItemOptions.makeOptions((ViewGroup) fragmentView, view)
            .setDimAlpha(40)
            .add(R.drawable.menu_delete_old, getString(R.string.Remove), () -> edit(remove))
            .show();
    }

    private void chooseExceptions() {
        final ArrayList<Long> channels = new ArrayList<>();
        final ArrayList<MessagesController.DialogFilter> folders = getFeed().getFolders();
        for (int i = 0; i < folders.size(); i++) {
            if (folderId != FeedFilters.COMMON && folders.get(i).id != folderId) {
                continue;
            }
            for (long dialogId : folders.get(i).alwaysShow) {
                if (!channels.contains(dialogId)) {
                    channels.add(dialogId);
                }
            }
        }
        final ArrayList<Long> before = new ArrayList<>(getRule().exceptions);
        final UsersSelectActivity fragment = new UsersSelectActivity(true, new ArrayList<>(before), 0);
        fragment.noChatTypes = true;
        fragment.feedChannels = true;
        fragment.feedChannelsToChoose = channels;
        fragment.setDelegate((ids, flags) -> {
            for (long dialogId : before) {
                // channels that aren't loaded yet have no chip on that screen
                if (getMessagesController().getChat(-dialogId) == null && !ids.contains(dialogId)) {
                    ids.add(dialogId);
                }
            }
            edit(rule -> {
                rule.exceptions.clear();
                rule.exceptions.addAll(ids);
            });
        });
        presentFragment(fragment);
    }

    private void showAddText() {
        final boolean isSite = type == FeedFilters.LINKS;
        showTextDialog(
            getString(isSite ? R.string.FeedFilterAddSite : R.string.FeedFilterAddWord),
            getString(isSite ? R.string.BrowserSettingsAddHint : R.string.FeedFilterWordHint),
            isSite,
            text -> {
                final String value = isSite ? FeedFilters.normalizeSite(text) : text.trim();
                final String key = isSite ? value : FeedFilters.normalizeText(value);
                if (TextUtils.isEmpty(key) || isSite && value.indexOf(' ') >= 0) {
                    return false;
                }
                for (String added : getRule().list) {
                    if (key.equals(isSite ? added : FeedFilters.normalizeText(added))) {
                        return true;
                    }
                }
                edit(rule -> rule.list.add(0, value));
                return true;
            }
        );
    }

    /** The dialog of the in-app browser's list of websites. */
    private void showTextDialog(String title, String hint, boolean isSite, Utilities.CallbackReturn<String, Boolean> whenDone) {
        final Context context = getContext();
        if (context == null) {
            return;
        }
        final AlertDialog[] dialog = new AlertDialog[1];
        final AlertDialog.Builder builder = new AlertDialog.Builder(context, resourceProvider);
        builder.setTitle(title);

        final ThemedCursorEditText editText = new ThemedCursorEditText(context);
        editText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        ThemeBind.textColor(editText, Theme.key_dialogTextBlack, resourceProvider);
        ThemeBind.hintTextColor(editText, Theme.key_groupcreate_hintText, resourceProvider);
        editText.setHint(hint);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | (isSite ? InputType.TYPE_TEXT_VARIATION_URI : 0));
        editText.setImeOptions(EditorInfo.IME_ACTION_DONE);
        editText.setSingleLine(true);
        editText.setFocusable(true);
        editText.setPadding(dp(16), dp(13), dp(16), dp(13));
        editText.setCursorWidth(1.5f);
        editText.setCursorColorKey(Theme.key_windowBackgroundWhiteBlueText4, resourceProvider);
        ThemeBind.fillBackground(editText, Theme.createRoundRectDrawable(dp(22), Theme.multAlpha(getThemedColor(Theme.key_dialogTextBlack), 0.06f)), ThemeBind.multAlpha(Theme.key_dialogTextBlack, 0.06f), resourceProvider);

        final Runnable done = () -> {
            if (!whenDone.run(editText.getText().toString())) {
                AndroidUtilities.shakeView(editText);
                return;
            }
            if (dialog[0] != null) {
                dialog[0].dismiss();
            }
        };
        editText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                done.run();
                return true;
            }
            return false;
        });

        final LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.VERTICAL);
        container.addView(editText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 4, 24, 9));
        builder.makeCustomMaxHeight();
        builder.setView(container);
        builder.setWidth(Math.min(dp(320), AndroidUtilities.displaySize.x * 85 / 100));
        builder.setPositiveButton(getString(R.string.Done), (d, which) -> done.run());
        builder.setNegativeButton(getString(R.string.Cancel), (d, which) -> d.dismiss());

        dialog[0] = builder.create();
        dialog[0].setDismissDialogByButtons(false);
        dialog[0].setOnShowListener(d -> {
            editText.requestFocus();
            AndroidUtilities.showKeyboard(editText);
        });
        showDialog(dialog[0], d -> AndroidUtilities.hideKeyboard(editText));
    }
}
