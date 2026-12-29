package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.FeedController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/** Settings of the whole feed, opened from its header. */
public class FeedSettingsActivity extends UniversalFragment {

    private static final int ID_MAIN_THEME = 1;
    private static final int ID_FILTERS = 2;
    private static final int ID_CREATE_THEME = 3;
    private static final int ID_RECOMMENDATIONS = 4;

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
        return getString(R.string.FeedSettings);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        items.add(UItem.asSettingsCell(ID_MAIN_THEME, R.drawable.msg_home, getString(R.string.FeedMainTheme), getMainThemeName()));
        items.add(UItem.asSettingsCell(ID_FILTERS, R.drawable.msg_customize, getString(R.string.FeedFilters)));
        items.add(UItem.asSettingsCell(ID_CREATE_THEME, R.drawable.msg_add, getString(R.string.FeedCreateFolder)));
        items.add(UItem.asShadow(null));
        items.add(UItem.asCheck(ID_RECOMMENDATIONS, getString(R.string.FeedRecommendations)).setChecked(getFeed().hasRecommendations()));
        items.add(UItem.asShadow(getString(R.string.FeedRecommendationsInfo)));
    }

    private CharSequence getMainThemeName() {
        final int main = getFeed().getMainFolder();
        if (main == FeedController.MAIN_LEFTMOST) {
            return getString(R.string.FeedMainThemeLeft);
        } else if (main == FeedController.MAIN_RIGHTMOST) {
            return getString(R.string.FeedMainThemeRight);
        }
        for (MessagesController.DialogFilter theme : getFeed().getFolders()) {
            if (theme.id == main) {
                return theme.name;
            }
        }
        return getString(R.string.FeedMainThemeLast);
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_MAIN_THEME) {
            chooseMainTheme();
        } else if (item.id == ID_FILTERS) {
            presentFragment(FeedFiltersActivity.ofFeed());
        } else if (item.id == ID_CREATE_THEME) {
            presentFragment(FilterCreateActivity.ofFeed(null, null));
        } else if (item.id == ID_RECOMMENDATIONS) {
            getFeed().setRecommendationsEnabled(!getFeed().hasRecommendations());
            listView.adapter.update(true);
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
        values.add(FeedController.MAIN_LEFTMOST);
        names.add(getString(R.string.FeedMainThemeLeft));
        values.add(FeedController.MAIN_RIGHTMOST);
        names.add(getString(R.string.FeedMainThemeRight));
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
}
