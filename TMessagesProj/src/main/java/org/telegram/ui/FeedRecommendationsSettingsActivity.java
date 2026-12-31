package org.telegram.ui;

import org.telegram.tlgen.*;
import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
import org.telegram.messenger.FeedRecommendations;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.SimpleTextView;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.AnimatedEmojiDrawable;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.SeekBarView;
import org.telegram.ui.Components.Switch;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;

/** Settings of the theme that chooses its posts by itself, see {@link FeedRecommendations}. */
public class FeedRecommendationsSettingsActivity extends UniversalFragment {

    private static final int ID_FILTERS = 1;
    private static final int ID_PERIOD = 2;
    private static final int ID_ALL = 3;
    private static final int ID_POPULAR = 4;
    private static final int ID_COUNT = 5;
    private static final int ID_HIDDEN = 6;
    private static final int ID_APPEARANCE = 7;
    private static final int ID_THEME = 100;

    private FeedController getFeed() {
        return FeedController.getInstance(currentAccount);
    }

    private FeedRecommendations getRecommendations() {
        return getFeed().getRecommendations();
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
    protected CharSequence getTitle() {
        return getString(R.string.FeedRecommendations);
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) {
            listView.adapter.update(false);
        }
    }

    private static String getPeriodName(int days) {
        return getString(days == 1 ? R.string.FeedPeriodDay : days == 3 ? R.string.FeedPeriodThreeDays : R.string.FeedPeriodWeek);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asButton(ID_APPEARANCE, R.drawable.menu_edit_appearance, getString(R.string.FeedAppearance)));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader(getString(R.string.FeedRecommendationsChoice)));
        items.add(UItem.asButton(ID_PERIOD, getString(R.string.FeedRecommendationsPeriod), getPeriodName(getRecommendations().getPeriod())));
        items.add(UItem.asRadio(ID_ALL, getString(R.string.FeedRecommendationsAll)).setChecked(!getRecommendations().isOnlyPopular()));
        items.add(UItem.asRadio(ID_POPULAR, getString(R.string.FeedRecommendationsPopular)).setChecked(getRecommendations().isOnlyPopular()));
        items.add(CountCell.Factory.as(ID_COUNT, getRecommendations().getPostsPerChannel(), getRecommendations()::setPostsPerChannel));
        items.add(UItem.asShadow(getString(R.string.FeedRecommendationsPopularInfo)));

        final ArrayList<MessagesController.DialogFilter> themes = getFeed().getOwnFolders();
        if (!themes.isEmpty()) {
            items.add(UItem.asHeader(getString(R.string.FeedRecommendationsSources)));
            for (MessagesController.DialogFilter theme : themes) {
                items.add(ThemeCell.Factory.as(ID_THEME + theme.id, theme, getRecommendations().isFolderUsed(theme.id)));
            }
            items.add(UItem.asShadow(null));
        }

        final FeedFilters filters = getFeed().getFilters();
        items.add(FeedSettingsActivity.FiltersCell.Factory.as(ID_FILTERS, filters.hasOwnRules(FeedRecommendations.FOLDER_ID) ?
                FeedFiltersActivity.getSummary(filters, FeedRecommendations.FOLDER_ID) : getString(R.string.FeedFiltersUseCommon)));
        items.add(UItem.asShadow(null));

        final int hiddenCount = getRecommendations().getHidden().size();
        if (hiddenCount > 0) {
            items.add(UItem.asButton(ID_HIDDEN, R.drawable.msg_archive_hide, getString(R.string.FeedHiddenChannels), LocaleController.formatNumber(hiddenCount, ' ')));
            items.add(UItem.asShadow(getString(R.string.FeedHiddenChannelsInfo)));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_FILTERS) {
            presentFragment(FeedFiltersActivity.ofFolder(FeedRecommendations.FOLDER_ID));
        } else if (item.id == ID_APPEARANCE) {
            presentFragment(FeedAppearanceActivity.ofFolder(FeedRecommendations.FOLDER_ID));
        } else if (item.id == ID_PERIOD) {
            choosePeriod();
        } else if (item.id == ID_ALL || item.id == ID_POPULAR) {
            getRecommendations().setOnlyPopular(item.id == ID_POPULAR);
            listView.adapter.update(true);
        } else if (item.id == ID_HIDDEN) {
            openHidden();
        } else if (item.object instanceof MessagesController.DialogFilter) {
            final int id = ((MessagesController.DialogFilter) item.object).id;
            if (getRecommendations().setFolderUsed(id, !getRecommendations().isFolderUsed(id))) {
                listView.adapter.update(true);
            } else {
                AndroidUtilities.shakeViewSpring(view, -4); // the last one
            }
        }
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    private void choosePeriod() {
        if (getParentActivity() == null) {
            return;
        }
        final String[] names = new String[FeedRecommendations.PERIODS.length];
        int chosen = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = getPeriodName(FeedRecommendations.PERIODS[i]);
            if (FeedRecommendations.PERIODS[i] == getRecommendations().getPeriod()) {
                chosen = i;
            }
        }
        showDialog(AlertsCreator.createSingleChoiceDialog(getParentActivity(), names, getString(R.string.FeedRecommendationsPeriod), chosen, (dialog, which) -> {
            getRecommendations().setPeriod(FeedRecommendations.PERIODS[which]);
            listView.adapter.update(true);
        }));
    }

    private boolean openingHidden;

    /** The names of these channels may not be in the memory. */
    private void openHidden() {
        if (openingHidden) {
            return;
        }
        openingHidden = true;
        final ArrayList<Long> ids = getRecommendations().getHidden();
        getMessagesStorage().getStorageQueue().postRunnable(() -> {
            final ArrayList<Long> chatIds = new ArrayList<>();
            for (long dialogId : ids) {
                chatIds.add(-dialogId);
            }
            final ArrayList<TLGen_Chat> chats = getMessagesStorage().getChats(chatIds);
            AndroidUtilities.runOnUIThread(() -> {
                openingHidden = false;
                if (getParentActivity() == null || isFinishing() || isPaused) {
                    return;
                }
                getMessagesController().putChats(chats, true);
                final PrivacyUsersActivity fragment = new PrivacyUsersActivity(PrivacyUsersActivity.TYPE_FEED_HIDDEN, ids, true, false);
                fragment.setDelegate((left, added) -> {
                    for (long dialogId : getRecommendations().getHidden()) {
                        if (!left.contains(dialogId)) {
                            getRecommendations().showChannel(dialogId, new ArrayList<>());
                        }
                    }
                });
                presentFragment(fragment);
            });
        });
    }

    // rows

    /** How many posts of a channel are chosen: the row of the size of files from the settings of the autoload. */
    @SuppressLint("ViewConstructor")
    private static class CountCell extends FrameLayout implements Theme.Colorable {
        private final TextView textView;
        private final TextView valueTextView;
        private final SeekBarView seekBar;
        private final Theme.ResourcesProvider resourcesProvider;
        private int value = FeedRecommendations.MIN_POSTS;
        private boolean needDivider;
        private Utilities.Callback<Integer> whenChosen;

        CountCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.resourcesProvider = resourcesProvider;
            setWillNotDraw(false);

            textView = new TextView(context);
            ThemeBind.textColor(textView, Theme.key_windowBackgroundWhiteBlackText, resourcesProvider);
            textView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            textView.setSingleLine(true);
            textView.setGravity((LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP);
            textView.setEllipsize(TextUtils.TruncateAt.END);
            textView.setText(getString(R.string.FeedRecommendationsCount));
            textView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(textView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 30, (LocaleController.isRTL ? Gravity.RIGHT : Gravity.LEFT) | Gravity.TOP, LocaleController.isRTL ? 140 : 21, 13, LocaleController.isRTL ? 21 : 140, 0));

            valueTextView = new TextView(context);
            ThemeBind.textColor(valueTextView, Theme.key_windowBackgroundWhiteValueText, resourcesProvider);
            valueTextView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            valueTextView.setSingleLine(true);
            valueTextView.setGravity((LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.TOP);
            valueTextView.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(valueTextView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 30, (LocaleController.isRTL ? Gravity.LEFT : Gravity.RIGHT) | Gravity.TOP, 21, 13, 21, 0));

            seekBar = new SeekBarView(context, resourcesProvider) {
                @Override
                public boolean onTouchEvent(MotionEvent event) {
                    if (event.getAction() == MotionEvent.ACTION_DOWN) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return super.onTouchEvent(event);
                }
            };
            seekBar.setReportChanges(true);
            seekBar.setSeparatorsCount(getMax() + 1);
            seekBar.setDelegate(new SeekBarView.SeekBarViewDelegate() {
                @Override
                public void onSeekBarDrag(boolean stop, float progress) {
                    setValue(FeedRecommendations.MIN_POSTS + Math.round(getMax() * progress));
                    // the posts are chosen again only when the finger is up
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
                    return textView.getText() + " " + valueTextView.getText();
                }

                @Override
                public int getStepsCount() {
                    return getMax();
                }
            });
            seekBar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(seekBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 30, Gravity.TOP | Gravity.LEFT, 6, 36, 6, 0));
            updateColors();
        }

        private static int getMax() {
            return FeedRecommendations.MAX_POSTS - FeedRecommendations.MIN_POSTS;
        }

        private void setValue(int value) {
            this.value = value;
            valueTextView.setText(formatString(R.string.FeedRecommendationsCountValue, value));
        }

        void set(int value, boolean divider, Utilities.Callback<Integer> whenChosen) {
            this.whenChosen = whenChosen;
            needDivider = divider;
            setValue(value);
            seekBar.setProgress((value - FeedRecommendations.MIN_POSTS) / (float) getMax());
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(80), MeasureSpec.EXACTLY));
            seekBar.setProgress((value - FeedRecommendations.MIN_POSTS) / (float) getMax());
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (needDivider) {
                canvas.drawLine(LocaleController.isRTL ? 0 : dp(20), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? dp(20) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
            }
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

        public static class Factory extends UItem.UItemFactory<CountCell> {
            static { setup(new Factory()); }

            @Override
            public CountCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new CountCell(context, resourcesProvider);
            }

            @Override
            @SuppressWarnings("unchecked")
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((CountCell) view).set(item.intValue, divider, (Utilities.Callback<Integer>) item.object);
            }

            @Override
            public boolean isClickable() {
                return false;
            }

            public static UItem as(int id, int value, Utilities.Callback<Integer> whenChosen) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.intValue = value;
                item.object = whenChosen;
                return item;
            }
        }
    }

    /** A theme with its photo, the number of its channels and a switch. */
    @SuppressLint("ViewConstructor")
    private static class ThemeCell extends FrameLayout {
        private final int currentAccount;
        private final BackupImageView avatarView;
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final SimpleTextView nameView;
        private final TextView countView;
        private final Switch checkBox;
        private int themeId = -1;
        private boolean needDivider;

        ThemeCell(Context context, int currentAccount, Theme.ResourcesProvider resourcesProvider) {
            super(context);
            this.currentAccount = currentAccount;
            setWillNotDraw(false);
            final boolean rtl = LocaleController.isRTL;
            final int side = rtl ? Gravity.RIGHT : Gravity.LEFT;

            avatarView = new BackupImageView(context);
            avatarView.setRoundRadius(dp(23));
            addView(avatarView, LayoutHelper.createFrame(46, 46, side | Gravity.CENTER_VERTICAL, rtl ? 0 : 16, 0, rtl ? 16 : 0, 0));

            nameView = new SimpleTextView(context);
            ThemeBind.textColor(nameView, Theme.key_windowBackgroundWhiteBlackText, resourcesProvider);
            nameView.setTextSize(16);
            nameView.setMaxLines(1);
            nameView.setGravity(side | Gravity.CENTER_VERTICAL);
            nameView.setEmojiColor(Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider));
            addView(nameView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 22, side | Gravity.TOP, rtl ? 80 : 74, 13, rtl ? 74 : 80, 0));

            countView = new TextView(context);
            ThemeBind.textColor(countView, Theme.key_windowBackgroundWhiteGrayText2, resourcesProvider);
            countView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            countView.setSingleLine(true);
            countView.setGravity(side | Gravity.CENTER_VERTICAL);
            addView(countView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 20, side | Gravity.TOP, rtl ? 80 : 74, 36, rtl ? 74 : 80, 0));

            checkBox = new Switch(context, resourcesProvider);
            checkBox.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked, Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
            checkBox.setFocusable(false);
            addView(checkBox, LayoutHelper.createFrame(37, 40, (rtl ? Gravity.LEFT : Gravity.RIGHT) | Gravity.CENTER_VERTICAL, 21, 0, 21, 0));
        }

        void set(MessagesController.DialogFilter theme, boolean checked, boolean divider) {
            FeedController.getInstance(currentAccount).setFolderAvatar(avatarView, avatarDrawable, theme.id, theme.name);
            CharSequence title = Emoji.replaceEmoji(theme.name, nameView.getPaint().getFontMetricsInt(), false);
            title = MessageObject.replaceAnimatedEmoji(title, theme.entities, nameView.getPaint().getFontMetricsInt());
            nameView.setEmojiCacheType(theme.title_noanimate ? AnimatedEmojiDrawable.CACHE_TYPE_NOANIMATE_FOLDER : AnimatedEmojiDrawable.CACHE_TYPE_MESSAGES);
            nameView.setText(title);
            countView.setText(formatPluralString("Channels", theme.alwaysShow.size()));
            checkBox.setChecked(checked, themeId == theme.id);
            themeId = theme.id;
            needDivider = divider;
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(70), MeasureSpec.EXACTLY));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (needDivider) {
                canvas.drawLine(LocaleController.isRTL ? 0 : dp(74), getMeasuredHeight() - 1, getMeasuredWidth() - (LocaleController.isRTL ? dp(74) : 0), getMeasuredHeight() - 1, Theme.dividerPaint);
            }
        }

        @Override
        public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName("android.widget.Switch");
            info.setCheckable(true);
            info.setChecked(checkBox.isChecked());
            info.setContentDescription(nameView.getText() + ", " + countView.getText());
        }

        public static class Factory extends UItem.UItemFactory<ThemeCell> {
            static { setup(new Factory()); }

            @Override
            public ThemeCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new ThemeCell(context, currentAccount, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                ((ThemeCell) view).set((MessagesController.DialogFilter) item.object, item.checked, divider);
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return a.checked == b.checked;
            }

            static UItem as(int id, MessagesController.DialogFilter theme, boolean checked) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = id;
                item.object = theme;
                item.checked = checked;
                return item;
            }
        }
    }
}
