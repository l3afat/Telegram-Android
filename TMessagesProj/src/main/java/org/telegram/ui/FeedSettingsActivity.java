package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckBoxCell;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;
import java.util.HashSet;

/** Settings of the whole feed, opened from its header. */
public class FeedSettingsActivity extends UniversalFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int ID_FILTERS = 1;
    private static final int ID_CREATE_THEME = 2;
    private static final int ID_MAIN_THEME = 3;
    private static final int ID_COUNTER = 4;
    private static final int ID_RESTORE = 5;
    private static final int ID_APPEARANCE = 6;

    private Drawable addIcon;
    private FeedDataRestorer restorer;

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
    }

    @Override
    public boolean onFragmentCreate() {
        restorer = new FeedDataRestorer(this);
        getNotificationCenter().addObserver(this, NotificationCenter.feedBackupUpdated);
        getNotificationCenter().addObserver(this, NotificationCenter.feedFoldersUpdated);
        getFeed().getBackup().find();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        getNotificationCenter().removeObserver(this, NotificationCenter.feedBackupUpdated);
        getNotificationCenter().removeObserver(this, NotificationCenter.feedFoldersUpdated);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (listView != null) {
            listView.adapter.update(id == NotificationCenter.feedBackupUpdated);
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

    /** The blue circle with a plus. */
    static Drawable createAddIcon(Context context, Theme.ResourcesProvider resourcesProvider) {
        final Drawable circle = context.getResources().getDrawable(R.drawable.poll_add_circle).mutate();
        final Drawable plus = context.getResources().getDrawable(R.drawable.poll_add_plus).mutate();
        circle.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_switchTrackChecked, resourcesProvider), PorterDuff.Mode.MULTIPLY));
        plus.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_checkboxCheck, resourcesProvider), PorterDuff.Mode.MULTIPLY));
        return new CombinedDrawable(circle, plus) {
            { translateX = dp(2); }

            @Override
            public void setColorFilter(android.graphics.ColorFilter colorFilter) {}
        };
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        addIcon = createAddIcon(context, getResourceProvider());
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        listView.listenReorder((section, items) -> {
            final ArrayList<Integer> ids = new ArrayList<>();
            for (UItem item : items) {
                ids.add(((MessagesController.DialogFilter) item.object).id);
            }
            getFeed().setFoldersOrder(ids);
        });
        listView.setReorderLongPressEnabled(false); // by the handle, as the folders of chats
        listView.allowReorder(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.FeedSettings);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(ID_APPEARANCE, R.drawable.menu_edit_appearance, getString(R.string.FeedAppearance)));
        items.add(UItem.asShadow(getString(R.string.FeedAppearanceInfo)));

        items.add(UItem.asHeader(getString(R.string.FeedThemes)));
        adapter.reorderSectionStart();
        for (MessagesController.DialogFilter theme : getFeed().getAllFolders()) {
            items.add(ThemeCell.Factory.as(theme, isHidden(theme), this::openOptions));
        }
        adapter.reorderSectionEnd();
        items.add(UItem.asButton(ID_CREATE_THEME, addIcon, getString(R.string.FeedCreateTheme)).accent());
        items.add(UItem.asShadow(null));

        items.add(UItem.asButton(ID_MAIN_THEME, getString(R.string.FeedMainTheme), getMainThemeName()));
        items.add(UItem.asShadow(getString(R.string.FeedMainThemeInfo)));

        items.add(FiltersCell.Factory.as(ID_FILTERS, FeedFiltersActivity.getSummary(getFeed().getFilters(), FeedFilters.COMMON)));
        items.add(UItem.asShadow(getString(R.string.FeedFiltersAll)));

        items.add(UItem.asButtonCheck(ID_COUNTER, getString(R.string.FeedCounter), getCounterInfo()).setChecked(getFeed().isCounterEnabled()));
        items.add(UItem.asShadow(getString(R.string.FeedCounterInfo)));

        if (getFeed().getBackup().getLastTime() != 0) {
            items.add(UItem.asButton(ID_RESTORE, getString(R.string.FeedBackupRestore)).accent());
            items.add(UItem.asShadow(getBackupInfo()));
        }
    }

    private CharSequence getCounterInfo() {
        if (!getFeed().isCounterEnabled()) {
            return getString(R.string.FeedCounterOff);
        }
        final ArrayList<String> names = new ArrayList<>();
        boolean allOwn = true;
        for (MessagesController.DialogFilter theme : getFeed().getOwnFolders()) {
            if (getFeed().isFolderCounted(theme.id)) {
                names.add(theme.name);
            } else {
                allOwn = false;
            }
        }
        final boolean recommendations = getFeed().hasRecommendations() && getFeed().isFolderCounted(FeedRecommendations.FOLDER_ID);
        if (allOwn) {
            return getString(recommendations ? R.string.FeedCounterAll : R.string.FeedCounterOwn);
        }
        if (recommendations) {
            names.add(getString(R.string.FeedRecommendations));
        }
        return names.isEmpty() ? getString(R.string.FeedCounterNone) : TextUtils.join(", ", names);
    }

    private CharSequence getBackupInfo() {
        final String date = FeedDataRestorer.formatDate(getFeed().getBackup().getLastTime());
        int count = getFeed().getBackup().getLastThemesCount();
        if (count < 0) {
            count = getFeed().getOwnFolders().size();
        }
        final String text = formatString(R.string.FeedBackupContents, date, FeedDataRestorer.formatThemes(count));
        final SpannableString info = new SpannableString(text);
        final int start = text.indexOf(date);
        if (start >= 0) {
            info.setSpan(new ForegroundColorSpan(getThemedColor(Theme.key_windowBackgroundWhiteBlueText2)), start, start + date.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return info;
    }

    /** Only the recommendations can be hidden. */
    private boolean isHidden(MessagesController.DialogFilter theme) {
        return getFeed().getFolder(theme.id) == null;
    }

    private CharSequence getMainThemeName() {
        final int main = getFeed().getMainFolder();
        final MessagesController.DialogFilter theme = getFeed().getFolder(main);
        return theme != null ? theme.name : getString(R.string.FeedMainThemeLast);
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.object instanceof MessagesController.DialogFilter) {
            presentFragment(new FeedThemeActivity(((MessagesController.DialogFilter) item.object).id));
        } else if (item.id == ID_MAIN_THEME) {
            chooseMainTheme();
        } else if (item.id == ID_FILTERS) {
            presentFragment(FeedFiltersActivity.ofFeed());
        } else if (item.id == ID_APPEARANCE) {
            presentFragment(FeedAppearanceActivity.ofFeed());
        } else if (item.id == ID_CREATE_THEME) {
            presentFragment(FilterCreateActivity.ofFeed(null, null));
        } else if (item.id == ID_COUNTER) {
            // the switch and the row itself are separate, as in the settings of notifications
            if (LocaleController.isRTL ? x <= dp(76) : x >= view.getMeasuredWidth() - dp(76)) {
                getFeed().setCounterEnabled(!getFeed().isCounterEnabled());
                listView.adapter.update(true);
            } else {
                chooseCountedThemes();
            }
        } else if (item.id == ID_RESTORE) {
            restorer.start();
        }
    }

    /** The sheet of the settings of the media autoload: a tick for each theme whose unread posts are counted. */
    private void chooseCountedThemes() {
        final Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final ArrayList<MessagesController.DialogFilter> themes = getFeed().getFolders();
        if (themes.isEmpty()) {
            return;
        }
        final BottomSheet.Builder builder = new BottomSheet.Builder(context);
        builder.setApplyTopPadding(false);
        builder.setApplyBottomPadding(false);
        final LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        builder.setCustomView(layout);

        final HeaderCell headerCell = new HeaderCell(context, Theme.key_dialogTextBlue2, 21, 15, false);
        headerCell.setText(getString(R.string.FeedCounter));
        layout.addView(headerCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final LinearLayout listLayout = new LinearLayout(context);
        listLayout.setOrientation(LinearLayout.VERTICAL);
        final TextCheckBoxCell[] cells = new TextCheckBoxCell[themes.size()];
        for (int i = 0; i < cells.length; i++) {
            final TextCheckBoxCell cell = cells[i] = new TextCheckBoxCell(context, true, false);
            cell.setTextAndCheck(themes.get(i).name, getFeed().isFolderCounted(themes.get(i).id), i < cells.length - 1);
            cell.setBackgroundDrawable(Theme.getSelectorDrawable(false));
            cell.setOnClickListener(v -> cell.setChecked(!cell.isChecked()));
            listLayout.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 50));
        }
        final ScrollView scrollView = new ScrollView(context); // there may be more of them than fit
        scrollView.addView(listLayout);
        layout.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        final View divider = new View(context);
        ThemeBind.backgroundColor(divider, Theme.key_divider);
        layout.addView(divider, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));

        final FrameLayout buttonsLayout = new FrameLayout(context);
        buttonsLayout.setPadding(dp(8), dp(8), dp(8), dp(8));
        layout.addView(buttonsLayout, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 52));
        addSheetButton(buttonsLayout, R.string.Cancel, Gravity.LEFT, v -> builder.getDismissRunnable().run());
        addSheetButton(buttonsLayout, R.string.Save, Gravity.RIGHT, v -> {
            final HashSet<Integer> counted = new HashSet<>();
            for (int i = 0; i < cells.length; i++) {
                if (cells[i].isChecked()) {
                    counted.add(themes.get(i).id);
                }
            }
            getFeed().setCountedFolders(counted);
            builder.getDismissRunnable().run();
            listView.adapter.update(true);
        });
        final BottomSheet sheet = builder.create();
        sheet.setCanDismissWithSwipe(cells.length * dp(50) < AndroidUtilities.displaySize.y - dp(200)); // otherwise the list is scrolled
        showDialog(sheet);
    }

    private static void addSheetButton(FrameLayout layout, int text, int gravity, View.OnClickListener onClick) {
        final TextView button = new TextView(layout.getContext());
        button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        ThemeBind.textColor(button, Theme.key_dialogTextBlue2);
        button.setGravity(Gravity.CENTER);
        button.setTypeface(AndroidUtilities.bold());
        button.setText(getString(text).toUpperCase());
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setOnClickListener(onClick);
        layout.addView(button, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 36, Gravity.TOP | gravity));
    }

    private void openOptions(ThemeCell cell) {
        final MessagesController.DialogFilter theme = cell.theme;
        final boolean recommendations = theme.id == FeedRecommendations.FOLDER_ID;
        final boolean hidden = isHidden(theme);
        ItemOptions.makeOptions(this, cell)
            .add(R.drawable.msg_customize, getString(R.string.FeedThemeSettings), () -> openThemeSettings(this, theme))
            .addIf(recommendations, hidden ? R.drawable.msg_stories_views : R.drawable.msg_archive_hide, getString(hidden ? R.string.FeedThemeShow : R.string.FeedThemeHide), () -> {
                getFeed().setRecommendationsEnabled(hidden);
                listView.adapter.update(true);
            })
            .addIf(!recommendations, R.drawable.msg_delete, getString(R.string.Delete), true, () -> showDeleteAlert(this, theme, () -> listView.adapter.update(true)))
            .show();
    }

    static void openThemeSettings(BaseFragment fragment, MessagesController.DialogFilter theme) {
        if (theme.id == FeedRecommendations.FOLDER_ID) {
            fragment.presentFragment(new FeedRecommendationsSettingsActivity());
        } else {
            fragment.presentFragment(FilterCreateActivity.ofFeed(theme, null));
        }
    }

    static void showDeleteAlert(BaseFragment fragment, MessagesController.DialogFilter theme, Runnable onDeleted) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        final AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity());
        builder.setTitle(getString(R.string.FeedThemeDelete));
        builder.setMessage(getString(R.string.FeedThemeDeleteAlert));
        builder.setNegativeButton(getString(R.string.Cancel), null);
        builder.setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
            FeedController.getInstance(fragment.getCurrentAccount()).removeFolder(theme);
            if (onDeleted != null) {
                onDeleted.run();
            }
        });
        final AlertDialog alertDialog = builder.create();
        fragment.showDialog(alertDialog);
        final TextView button = (TextView) alertDialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            ThemeBind.textColor(button, Theme.key_text_RedBold, fragment.getResourceProvider());
        }
    }

    private void chooseMainTheme() {
        if (getParentActivity() == null) {
            return;
        }
        final ArrayList<Integer> values = new ArrayList<>();
        final ArrayList<String> names = new ArrayList<>();
        values.add(FeedController.MAIN_LAST_OPENED);
        names.add(getString(R.string.FeedMainThemeLast));
        for (MessagesController.DialogFilter theme : getFeed().getFolders()) {
            values.add(theme.id);
            names.add(theme.name);
        }
        showDialog(AlertsCreator.createSingleChoiceDialog(getParentActivity(), names.toArray(new String[0]), getString(R.string.FeedMainTheme), values.indexOf(getFeed().getMainFolder()), (dialog, which) -> {
            getFeed().setMainFolder(values.get(which));
            listView.adapter.update(true);
        }));
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }

    // rows

    /** "Post filters" with what they do under it. */
    public static class FiltersCell extends TextCell {
        public FiltersCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context, resourcesProvider);
            heightDp = 60;
        }

        public void set(CharSequence summary) {
            setTextAndIcon(getString(R.string.FeedFilters), R.drawable.msg2_block2, false);
            setSubtitle(summary);
        }

        public static class Factory extends UItem.UItemFactory<FiltersCell> {
            static { setup(new Factory()); }

            @Override
            public FiltersCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new FiltersCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((FiltersCell) view).set(item.subtext);
            }

            public static UItem as(int id, CharSequence summary) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.subtext = summary;
                return item;
            }
        }
    }

    public interface OnThemeOptions {
        void open(ThemeCell cell);
    }

    /** The row of a chat folder in its settings: the handle, the name and the menu. */
    public static class ThemeCell extends FrameLayout {
        private final ImageView moveImageView;
        private final SimpleTextView textView;
        private final ImageView optionsImageView;
        private MessagesController.DialogFilter theme;
        private boolean needDivider;

        public ThemeCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            setWillNotDraw(false);
            final int side = LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT;

            moveImageView = new ImageView(context);
            moveImageView.setFocusable(false);
            moveImageView.setScaleType(ImageView.ScaleType.CENTER);
            moveImageView.setImageResource(R.drawable.list_reorder);
            ThemeBind.colorFilter(moveImageView, Theme.key_stickers_menu, PorterDuff.Mode.MULTIPLY);
            moveImageView.setContentDescription(getString(R.string.FilterReorder));
            moveImageView.setClickable(true);
            addView(moveImageView, LayoutHelper.createFrame(48, 48, side | Gravity.CENTER_VERTICAL, 7, 0, 6, 0));

            textView = new SimpleTextView(context);
            textView.setPadding(0, dp(4), 0, dp(4));
            ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText);
            textView.setTextSize(16);
            textView.setMaxLines(1);
            textView.setGravity(side | Gravity.CENTER_VERTICAL);
            textView.setEmojiColor(Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider));
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, side | Gravity.CENTER_VERTICAL, 64, 0, 64, 0));

            optionsImageView = new ImageView(context);
            optionsImageView.setFocusable(false);
            optionsImageView.setScaleType(ImageView.ScaleType.CENTER);
            ThemeBind.selectorBackground(optionsImageView, Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector)), null, ThemeBind.of(Theme.key_listSelector));
            ThemeBind.colorFilter(optionsImageView, Theme.key_stickers_menu, PorterDuff.Mode.MULTIPLY);
            optionsImageView.setImageResource(R.drawable.msg_actions);
            optionsImageView.setContentDescription(getString(R.string.AccDescrMoreOptions));
            addView(optionsImageView, LayoutHelper.createFrame(40, 40, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 6, 0, 6, 0));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(50), MeasureSpec.EXACTLY));
        }

        void set(MessagesController.DialogFilter theme, boolean hidden, boolean divider) {
            this.theme = theme;
            CharSequence title = Emoji.replaceEmoji(theme.name, textView.getPaint().getFontMetricsInt(), false);
            title = MessageObject.replaceAnimatedEmoji(title, theme.entities, textView.getPaint().getFontMetricsInt());
            textView.setEmojiCacheType(theme.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
            textView.setText(title);
            ThemeBind.textColor(textView, hidden ? Theme.key_windowBackgroundWhiteGrayText : Theme.key_windowBackgroundWhiteBlackText);
            needDivider = divider;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (needDivider) {
                canvas.drawLine(LocaleController.isRTL ? 0 : dp(62), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? dp(62) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
            }
        }

        public static class Factory extends UItem.UItemFactory<ThemeCell> {
            static { setup(new Factory()); }

            @Override
            public ThemeCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ThemeCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                final ThemeCell cell = (ThemeCell) view;
                cell.set((MessagesController.DialogFilter) item.object, item.checked, divider);
                cell.moveImageView.setOnTouchListener((v, event) -> {
                    if (event.getAction() == MotionEvent.ACTION_DOWN && listView.itemTouchHelper != null) {
                        listView.itemTouchHelper.startDrag(listView.getChildViewHolder(cell));
                    }
                    return false;
                });
                cell.optionsImageView.setOnClickListener(v -> ((OnThemeOptions) item.object2).open(cell));
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return a.checked == b.checked && a.text.equals(b.text);
            }

            public static UItem as(MessagesController.DialogFilter theme, boolean hidden, OnThemeOptions onOptions) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = 100 + theme.id;
                item.object = theme;
                item.object2 = onOptions;
                item.text = theme.name;
                item.checked = hidden;
                return item;
            }
        }
    }
}
