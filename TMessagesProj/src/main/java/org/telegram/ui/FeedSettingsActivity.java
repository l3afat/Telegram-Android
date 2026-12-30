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
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedBackup;
import org.telegram.messenger.FeedBackupStorage;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CombinedDrawable;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;

/** Settings of the whole feed, opened from its header. */
public class FeedSettingsActivity extends UniversalFragment {

    private static final int ID_FILTERS = 1;
    private static final int ID_CREATE_THEME = 2;
    private static final int ID_MAIN_THEME = 3;
    private static final int ID_COUNTER = 4;
    private static final int ID_SAVE = 5;
    private static final int ID_LOAD = 6;
    private static final int ID_SAVE_AUTO = 7;

    private Drawable addIcon;

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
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
        items.add(FiltersCell.Factory.as(ID_FILTERS, FeedFiltersActivity.getSummary(getFeed().getFilters(), FeedFilters.COMMON)));
        items.add(UItem.asShadow(getString(R.string.FeedFiltersAll)));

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

        items.add(UItem.asButtonCheck(ID_COUNTER, getString(R.string.FeedCounter), getString(R.string.FeedCounterInfo)).setChecked(getFeed().isCounterEnabled()));
        items.add(UItem.asShadow(null));

        final int lastTime = getFeed().getBackup().getLastTime();
        items.add(UItem.asHeader(getString(R.string.FeedBackup)));
        items.add(UItem.asButton(ID_SAVE, getString(R.string.FeedBackupSave)));
        items.add(UItem.asButton(ID_LOAD, getString(R.string.FeedBackupLoad)));
        items.add(UItem.asCheck(ID_SAVE_AUTO, getString(R.string.FeedBackupAuto)).setChecked(getFeed().getBackup().isAutomatic()));
        items.add(UItem.asShadow(getString(R.string.FeedBackupInfo) + (lastTime != 0 ? "\n\n" + formatString(R.string.FeedBackupLast, LocaleController.formatDateTime(lastTime, true)) : "")));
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
        } else if (item.id == ID_CREATE_THEME) {
            presentFragment(FilterCreateActivity.ofFeed(null, null));
        } else if (item.id == ID_COUNTER) {
            getFeed().setCounterEnabled(!getFeed().isCounterEnabled());
            listView.adapter.update(true);
        } else if (item.id == ID_SAVE_AUTO) {
            getFeed().getBackup().setAutomatic(!getFeed().getBackup().isAutomatic());
            listView.adapter.update(true);
        } else if (item.id == ID_SAVE) {
            saveThemes();
        } else if (item.id == ID_LOAD) {
            chooseCopy();
        }
    }

    // a copy of the themes

    private AlertDialog progressDialog;

    /** @return a wrapper that closes the progress, and does nothing if the user has closed it before */
    private <T> Utilities.Callback<T> withProgress(Utilities.Callback<T> done) {
        final AlertDialog dialog = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER, getResourceProvider());
        final boolean[] cancelled = new boolean[1];
        dialog.setOnCancelListener(d -> {
            cancelled[0] = true;
            progressDialog = null;
            getFeed().getBackup().cancelRestore();
        });
        dialog.showDelayed(300);
        progressDialog = dialog;
        return result -> {
            dialog.dismiss();
            if (progressDialog == dialog) {
                progressDialog = null;
            }
            if (!cancelled[0] && getParentActivity() != null && fragmentView != null) {
                done.run(result);
            }
        };
    }

    private void showResult(boolean success, CharSequence text) {
        BulletinFactory.of(this).createSimpleBulletin(success ? R.raw.contact_check : R.raw.error, text, 3).show();
    }

    private void saveThemes() {
        if (getParentActivity() == null || progressDialog != null) {
            return;
        }
        if (getFeed().getOwnFolders().isEmpty()) {
            showResult(false, getString(R.string.FeedBackupNothing));
            return;
        }
        getFeed().getBackup().save(withProgress(success -> {
            showResult(success, getString(success ? R.string.FeedBackupSaved : R.string.FeedBackupSaveFailed));
            listView.adapter.update(true);
        }));
    }

    private void chooseCopy() {
        if (getParentActivity() == null || progressDialog != null) {
            return;
        }
        getFeed().getBackup().list(withProgress(copies -> {
            if (copies == null) {
                showResult(false, getString(R.string.FeedBackupLoadFailed));
            } else if (copies.isEmpty()) {
                showResult(false, getString(R.string.FeedBackupNotFound));
            } else if (copies.size() == 1) {
                loadCopy(copies.get(0));
            } else {
                final String[] names = new String[copies.size()];
                for (int i = 0; i < names.length; i++) {
                    names[i] = LocaleController.formatDateTime(copies.get(i).date, true);
                }
                showDialog(AlertsCreator.createSingleChoiceDialog(getParentActivity(), names, getString(R.string.FeedBackupLoad), -1, (dialog, which) -> loadCopy(copies.get(which))));
            }
        }));
    }

    private void loadCopy(FeedBackupStorage.Copy copy) {
        getFeed().getBackup().load(copy, withProgress(content -> {
            if (content == null) {
                showResult(false, getString(R.string.FeedBackupLoadFailed));
                return;
            }
            final boolean empty = getFeed().getOwnFolders().isEmpty();
            final AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity(), getResourceProvider());
            builder.setTitle(getString(R.string.FeedBackupLoad));
            builder.setMessage(formatString(empty ? R.string.FeedBackupFound : R.string.FeedBackupFoundChoose, LocaleController.formatDateTime(content.date, true), content.themesCount));
            builder.setPositiveButton(getString(empty ? R.string.FeedBackupLoadButton : R.string.FeedBackupReplace), (dialog, which) -> restore(content, true));
            if (empty) {
                builder.setNegativeButton(getString(R.string.Cancel), null);
            } else {
                builder.setNegativeButton(getString(R.string.FeedBackupAdd), (dialog, which) -> restore(content, false));
                builder.setNeutralButton(getString(R.string.Cancel), null);
            }
            showDialog(builder.create());
        }));
    }

    private void restore(FeedBackup.Content content, boolean replace) {
        getFeed().getBackup().restore(content, replace, withProgress(skipped -> {
            if (skipped < 0) {
                showResult(false, getString(R.string.FeedBackupLoadFailed));
            } else {
                showResult(true, skipped > 0 ? formatString(R.string.FeedBackupLoadedWithout, skipped) : getString(R.string.FeedBackupLoaded));
            }
            listView.adapter.update(true);
        }));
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
            fragment.presentFragment(FeedFiltersActivity.ofFolder(theme.id)); // there is nothing else to set in it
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
