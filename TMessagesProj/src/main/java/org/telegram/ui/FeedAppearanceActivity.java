package org.telegram.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.FeedAppearance;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.FeedPostPreviewCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import org.telegram.ui.Components.UniversalRecyclerView;

import java.util.ArrayList;

/** How posts look in the feed: in all of it ({@link #ofFeed}) or in a folder ({@link #ofFolder}). */
public class FeedAppearanceActivity extends UniversalFragment {

    private static final int ID_OWN = 1;
    private static final int ID_PREVIEW = 2;
    private static final int ID_SETTING = 10;

    private final int folderId;
    private FeedPostPreviewCell preview;

    public static FeedAppearanceActivity ofFeed() {
        return new FeedAppearanceActivity(FeedAppearance.COMMON);
    }

    public static FeedAppearanceActivity ofFolder(int folderId) {
        return new FeedAppearanceActivity(folderId);
    }

    private FeedAppearanceActivity(int folderId) {
        this.folderId = folderId;
    }

    private FeedAppearance getAppearance() {
        return FeedController.getInstance(currentAccount).getAppearance();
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
        preview = new FeedPostPreviewCell(context, getParentLayout(), getAppearance().get(folderId));
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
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
        return getString(R.string.FeedAppearance);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final int appearance = getAppearance().get(folderId);
        if (folderId != FeedAppearance.COMMON) {
            final boolean own = getAppearance().hasOwn(folderId);
            items.add(UItem.asCheck(ID_OWN, getString(R.string.FeedAppearanceOwn)).setChecked(own));
            items.add(UItem.asShadow(getString(R.string.FeedAppearanceOwnInfo)));
            if (!own) {
                return;
            }
        }
        items.add(UItem.asHeader(getString(R.string.FeedAppearancePosts)));
        items.add(UItem.asCustom(ID_PREVIEW, preview));
        items.add(SwitchCell.Factory.as(FeedAppearance.WIDE, R.string.FeedAppearanceWide, R.drawable.pip_video_expand, appearance));
        items.add(SwitchCell.Factory.as(FeedAppearance.HIDE_REACTIONS, R.string.FeedAppearanceHideReactions, R.drawable.msg_reactions2, appearance));
        items.add(SwitchCell.Factory.as(FeedAppearance.HIDE_COMMENTS, R.string.FeedAppearanceHideComments, R.drawable.msg_discussion, appearance));
        items.add(UItem.asShadow(null));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_OWN) {
            getAppearance().setOwn(folderId, !getAppearance().hasOwn(folderId));
        } else if (item.id > ID_SETTING) {
            getAppearance().toggle(folderId, item.id - ID_SETTING);
        } else {
            return;
        }
        preview.setAppearance(getAppearance().get(folderId));
        listView.adapter.update(true);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    /** A switch with an icon. */
    private static class SwitchCell extends TextCell {
        private int setting;

        SwitchCell(Context context, Theme.ResourcesProvider resourcesProvider) {
            super(context, 20, false, true, resourcesProvider);
        }

        public static class Factory extends UItem.UItemFactory<SwitchCell> {
            static { setup(new Factory()); }

            @Override
            public SwitchCell createView(Context context, RecyclerListView listView, int currentAccount, int classGuid, Theme.ResourcesProvider resourcesProvider) {
                return new SwitchCell(context, resourcesProvider);
            }

            @Override
            public void bindView(View view, UItem item, boolean divider, UniversalAdapter adapter, UniversalRecyclerView listView) {
                final SwitchCell cell = (SwitchCell) view;
                if (cell.setting == item.id) {
                    cell.setChecked(item.checked);
                } else {
                    cell.setting = item.id;
                    cell.setTextAndCheckAndIcon(item.text, item.checked, item.iconResId, divider);
                }
            }

            static UItem as(int setting, int text, int icon, int appearance) {
                final UItem item = UItem.ofFactory(Factory.class);
                item.id = ID_SETTING + setting;
                item.text = getString(text);
                item.iconResId = icon;
                item.checked = (appearance & setting) != 0;
                return item;
            }

            @Override
            public boolean equals(UItem a, UItem b) {
                return a.id == b.id;
            }

            @Override
            public boolean contentsEquals(UItem a, UItem b) {
                return a.checked == b.checked;
            }
        }
    }
}
