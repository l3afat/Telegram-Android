package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;

/**
 * Takes the place of the tabs of {@link ScrollSlidingTextTabStrip} while they are reordered.
 * Everything here is as in {@link FilterTabsView}, the folders of the chats, but without the delete buttons.
 */
@SuppressWarnings("ViewConstructor")
class TabsReorderListView extends RecyclerListView {

    /** The tabs, in their order. */
    interface Tabs {
        int getCount();
        int getId(int position);
        int getWidth(int position);
        CharSequence getText(int position);
        int getTextColor(int id);
        int getSelectedId();
        void swap(int from, int to);
        /** A dragged tab is at its new place, or the reordering is over. */
        void onReordered();
        void invalidate();
    }

    private final Tabs tabs;
    private final TextPaint textPaint;
    private final LinearLayoutManager layoutManager;
    private final ListAdapter adapter;
    private final DefaultItemAnimator itemAnimator;

    private boolean isEditing;
    private long lastEditingAnimationTime;
    private boolean editingForwardAnimation;
    private float editingAnimationProgress;
    private boolean orderChanged;

    TabsReorderListView(Context context, Tabs tabs, TextPaint tabPaint, int selectorColorKey, Theme.ResourcesProvider resourcesProvider) {
        super(context, resourcesProvider);
        this.tabs = tabs;
        textPaint = new TextPaint(tabPaint);

        setClipChildren(false);
        itemAnimator = new DefaultItemAnimator() {
            @Override
            public void runPendingAnimations() {
                if (!mPendingRemovals.isEmpty() || !mPendingMoves.isEmpty() || !mPendingChanges.isEmpty() || !mPendingAdditions.isEmpty()) {
                    final ValueAnimator valueAnimator = ValueAnimator.ofFloat(0.1f);
                    valueAnimator.addUpdateListener(a -> {
                        TabsReorderListView.this.invalidate();
                        tabs.invalidate();
                    });
                    valueAnimator.setDuration(getMoveDuration());
                    valueAnimator.start();
                }
                super.runPendingAnimations();
            }

            @Override
            public boolean animateMove(RecyclerView.ViewHolder holder, ItemHolderInfo info, int fromX, int fromY, int toX, int toY) {
                final View view = holder.itemView;
                fromX += (int) view.getTranslationX();
                fromY += (int) view.getTranslationY();
                resetAnimation(holder);
                final int deltaX = toX - fromX;
                final int deltaY = toY - fromY;
                if (deltaX != 0) {
                    view.setTranslationX(-deltaX);
                }
                if (deltaY != 0) {
                    view.setTranslationY(-deltaY);
                }
                if (deltaX == 0 && deltaY == 0) {
                    dispatchMoveFinished(holder);
                    return false;
                }
                mPendingMoves.add(new MoveInfo(holder, fromX, fromY, toX, toY));
                return true;
            }

            @Override
            public void onMoveFinished(RecyclerView.ViewHolder item) {
                super.onMoveFinished(item);
                item.itemView.setTranslationX(0);
            }

            @Override
            public void endAnimation(RecyclerView.ViewHolder item) {
                super.endAnimation(item);
                item.itemView.setTranslationX(0);
            }
        };
        itemAnimator.setDelayAnimations(false);
        setItemAnimator(itemAnimator);
        setSelectorType(9);
        setSelectorRadius(6);
        ThemeBind.listSelectorColor(this, selectorColorKey, resourcesProvider);
        setLayoutManager(layoutManager = new LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false) {
            @Override
            public boolean supportsPredictiveItemAnimations() {
                return true;
            }
        });
        new ItemTouchHelper(new TouchHelperCallback()).attachToRecyclerView(this);
        setClipToPadding(false);
        setDrawSelectorBehind(true);
        adapter = new ListAdapter();
        adapter.setHasStableIds(true);
        setAdapter(adapter);
        setOnItemClickListener((view, position) -> {
            // the tabs are only moved
        });
        setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                TabsReorderListView.this.invalidate();
                tabs.invalidate();
            }
        });
        setAdaptiveOverScroll();
    }

    boolean isEditing() {
        return isEditing;
    }

    void setIsEditing(boolean value) {
        isEditing = value;
        editingForwardAnimation = true;
        invalidateViews();
        invalidate();
        adapter.notifyDataSetChanged();
        tabs.invalidate();
        if (!isEditing) {
            saveOrder();
        }
    }

    private void saveOrder() {
        if (orderChanged) {
            orderChanged = false;
            tabs.onReordered();
        }
    }

    /** @return false: all the tabs are still again */
    boolean updateEditingAnimation() {
        final long newTime = SystemClock.elapsedRealtime();
        final long dt = Math.min(17, newTime - lastEditingAnimationTime);
        lastEditingAnimationTime = newTime;
        if (!isEditing && editingAnimationProgress == 0.0f) {
            return false;
        }
        if (editingForwardAnimation) {
            final boolean lessZero = editingAnimationProgress <= 0;
            editingAnimationProgress += dt / 420.0f;
            if (!isEditing && lessZero && editingAnimationProgress >= 0) {
                editingAnimationProgress = 0;
            }
            if (editingAnimationProgress >= 1.0f) {
                editingAnimationProgress = 1.0f;
                editingForwardAnimation = false;
            }
        } else {
            final boolean greaterZero = editingAnimationProgress >= 0;
            editingAnimationProgress -= dt / 420.0f;
            if (!isEditing && greaterZero && editingAnimationProgress <= 0) {
                editingAnimationProgress = 0;
            }
            if (editingAnimationProgress <= -1.0f) {
                editingAnimationProgress = -1.0f;
                editingForwardAnimation = true;
            }
        }
        invalidateViews();
        invalidate();
        return true;
    }

    /** The one with the selector, null if it is scrolled away. */
    View getSelectedTabView() {
        for (int i = 0; i < getChildCount(); i++) {
            final View child = getChildAt(i);
            if (child instanceof TabView && ((TabView) child).id == tabs.getSelectedId()) {
                return child;
            }
        }
        return null;
    }

    /** @param x where the first tab begins, relative to its place in the not scrolled list */
    void setTabsScroll(int x) {
        layoutManager.scrollToPositionWithOffset(0, -x);
    }

    int getTabsScroll() {
        final int position = layoutManager.findFirstVisibleItemPosition();
        final View view = position == NO_POSITION ? null : layoutManager.findViewByPosition(position);
        if (view == null) {
            return 0;
        }
        int left = getPaddingLeft();
        for (int i = 0; i < position; i++) {
            left += tabs.getWidth(i);
        }
        return Math.max(0, left - view.getLeft());
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.EXACTLY) {
            int width = getPaddingLeft() + getPaddingRight();
            for (int i = 0; i < tabs.getCount(); i++) {
                width += tabs.getWidth(i);
            }
            if (MeasureSpec.getMode(widthSpec) == MeasureSpec.AT_MOST) {
                width = Math.min(width, MeasureSpec.getSize(widthSpec));
            }
            widthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY);
        }
        super.onMeasure(widthSpec, heightSpec);
    }

    private class TabView extends View {

        private int id = -1;
        private int position;
        private int width;
        private StaticLayout textLayout;

        TabView(Context context) {
            super(context);
        }

        void setTab(int position) {
            this.position = position;
            id = tabs.getId(position);
            width = tabs.getWidth(position);
            final CharSequence text = tabs.getText(position);
            textLayout = new StaticLayout(text, textPaint, dp(400), Layout.Alignment.ALIGN_NORMAL, 1.0f, 0, false);
            setContentDescription(text);
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(width, MeasureSpec.getSize(heightMeasureSpec));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            canvas.save();
            if (editingAnimationProgress != 0) {
                final float side = position % 2 == 0 ? 1.0f : -1.0f;
                final float p = editingAnimationProgress * side;
                final float s = (float) Math.sin((p + (position % 2)) * Math.PI * 2.5f);
                final float a = (float) (SystemClock.elapsedRealtime() / 400f * Math.PI * side);
                canvas.translate(
                    (float) (Math.cos(a) * dp(0.33f) * side),
                    (float) (Math.sin(a) * -dp(0.33f))
                );
                canvas.rotate(1.4f * s, getMeasuredWidth() / 2f, getMeasuredHeight() / 2f);
            }
            textPaint.setColor(tabs.getTextColor(id));
            canvas.translate(
                (getMeasuredWidth() - textLayout.getLineWidth(0)) / 2f - textLayout.getLineLeft(0),
                (getMeasuredHeight() - textLayout.getHeight()) / 2f
            );
            textLayout.draw(canvas);
            canvas.restore();
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {

        @Override
        public int getItemCount() {
            return tabs.getCount();
        }

        @Override
        public long getItemId(int position) {
            return tabs.getId(position);
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new RecyclerListView.Holder(new TabView(getContext()));
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            ((TabView) holder.itemView).setTab(position);
        }

        void swapElements(int fromIndex, int toIndex) {
            final int count = getItemCount();
            if (fromIndex < 0 || toIndex < 0 || fromIndex >= count || toIndex >= count) {
                return;
            }
            tabs.swap(fromIndex, toIndex);
            orderChanged = true;
            notifyItemMoved(fromIndex, toIndex);
        }
    }

    private class TouchHelperCallback extends ItemTouchHelper.Callback {

        @Override
        public boolean isLongPressDragEnabled() {
            return isEditing;
        }

        @Override
        public int getMovementFlags(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
            return makeMovementFlags(ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder source, @NonNull RecyclerView.ViewHolder target) {
            adapter.swapElements(source.getAdapterPosition(), target.getAdapterPosition());
            return true;
        }

        @Override
        public void onSelectedChanged(RecyclerView.ViewHolder viewHolder, int actionState) {
            if (actionState != ItemTouchHelper.ACTION_STATE_IDLE) {
                cancelClickRunnables(false);
                viewHolder.itemView.setPressed(true);
                ThemeBind.backgroundColor(viewHolder.itemView, Theme.key_actionBarDefault, resourcesProvider);
            }
            super.onSelectedChanged(viewHolder, actionState);
            if (viewHolder != null) {
                viewHolder.itemView.setTag(R.id.dragging, actionState == ItemTouchHelper.ACTION_STATE_DRAG ? true : null);
            }
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {

        }

        @Override
        public void clearView(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
            super.clearView(recyclerView, viewHolder);
            viewHolder.itemView.setPressed(false);
            viewHolder.itemView.setBackground(null);
            viewHolder.itemView.setTag(R.id.dragging, null);
            saveOrder();
        }
    }
}
