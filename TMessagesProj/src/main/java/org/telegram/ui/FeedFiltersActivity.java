package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.formatPluralString;
import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.FeedFilters;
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
import org.telegram.ui.Components.AlertsCreator.ThemedCursorEditText;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.web.WebBrowserSettings;

import java.util.ArrayList;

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
    private static final int ID_FILTER = 10;
    private static final int ID_FOLDER = 100;

    private final int folderId;
    private final int type;
    private Drawable addIcon;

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
            default:
                return R.string.FeedFilterWordsInfo;
        }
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
                items.add(UItem.asHeader(getString(R.string.Filters)));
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
            }
            if (!rule.exceptions.isEmpty()) {
                info.append(", ").append(formatPluralString("Exception", rule.exceptions.size()));
            }
            items.add(UItem.asButtonCheck(ID_FILTER + i, getString(getFilterName(i)), info).setChecked(rule.enabled));
        }
    }

    private void fillFilter(ArrayList<UItem> items) {
        final FeedFilters.Rule rule = getRule();
        items.add(UItem.asCheck(ID_ENABLED, getString(getFilterName(type))).setChecked(rule.enabled));
        items.add(UItem.asShadow(getString(getFilterInfo(type))));

        if (type == FeedFilters.LINKS) {
            items.add(UItem.asHeader(getString(R.string.FeedFilterLinksCount)));
            items.add(UItem.asIntSlideView(1, 0, rule.maxLinks, FeedFilters.MAX_LINKS_LIMIT, value -> Integer.toString(value), value -> {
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

        items.add(UItem.asHeader(getString(R.string.NotificationsExceptions)));
        items.add(UItem.asButton(ID_ADD_EXCEPTIONS, addIcon, getString(R.string.FeedAddChannels)).accent());
        for (long dialogId : rule.exceptions) {
            items.add(UItem.asFilterChat(true, dialogId));
        }
        items.add(UItem.asShadow(getString(R.string.FeedFilterExceptionsInfo)));
    }

    // clicks

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_OWN) {
            getFilters().setOwnRules(folderId, !getFilters().hasOwnRules(folderId));
            listView.adapter.update(true);
        } else if (item.id == ID_ENABLED) {
            edit(rule -> rule.enabled = !rule.enabled);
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
