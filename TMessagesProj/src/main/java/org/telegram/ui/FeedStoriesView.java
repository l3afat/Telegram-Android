package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Region;
import android.view.View;

import androidx.annotation.NonNull;

import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Stories.StoriesController;
import org.telegram.ui.Stories.StoriesUtilities;
import org.telegram.ui.Stories.StoryViewer;

import java.util.ArrayList;

/** The stories of the channels of the open folder of the feed, left of the title. */
public class FeedStoriesView extends View implements StoryViewer.PlaceProvider {

    private static final int MAX_AVATARS = 3;
    private static final int SIZE_DP = 34;
    private static final int STEP_DP = 20;

    private final BaseFragment fragment;
    private final int currentAccount;
    private final ArrayList<Long> dialogIds = new ArrayList<>();
    private final ImageReceiver[] avatars = new ImageReceiver[MAX_AVATARS];
    private final AvatarDrawable[] avatarDrawables = new AvatarDrawable[MAX_AVATARS];
    private final StoriesUtilities.AvatarStoryParams[] params = new StoriesUtilities.AvatarStoryParams[MAX_AVATARS];
    private final long[] shownIds = new long[MAX_AVATARS];
    private final Path clipPath = new Path();
    private int count;

    public FeedStoriesView(Context context, BaseFragment fragment) {
        super(context);
        this.fragment = fragment;
        this.currentAccount = fragment.getCurrentAccount();
        for (int i = 0; i < MAX_AVATARS; i++) {
            avatars[i] = new ImageReceiver(this);
            avatars[i].setCurrentAccount(currentAccount);
            avatars[i].setRoundRadius(dp(SIZE_DP));
            avatarDrawables[i] = new AvatarDrawable();
            params[i] = new StoriesUtilities.AvatarStoryParams(false, fragment.getResourceProvider());
        }
        setContentDescription(LocaleController.getString(R.string.FilterStories));
        setOnClickListener(v -> openStories());
        setVisibility(GONE);
    }

    /** Channels with stories, the ones with new stories first. Returns whether there are any. */
    public boolean setChannels(ArrayList<Long> channels) {
        final StoriesController stories = MessagesController.getInstance(currentAccount).getStoriesController();
        dialogIds.clear();
        int unread = 0;
        for (long dialogId : channels) {
            if (!stories.hasStories(dialogId)) {
                continue;
            }
            if (stories.hasUnreadStories(dialogId)) {
                dialogIds.add(unread++, dialogId);
            } else {
                dialogIds.add(dialogId);
            }
        }
        final int newCount = Math.min(MAX_AVATARS, dialogIds.size());
        for (int i = 0; i < MAX_AVATARS; i++) {
            final long dialogId = i < newCount ? dialogIds.get(i) : 0;
            if (shownIds[i] == dialogId) {
                continue;
            }
            shownIds[i] = dialogId;
            final TLRPC.Chat chat = dialogId != 0 ? MessagesController.getInstance(currentAccount).getChat(-dialogId) : null;
            if (chat != null) {
                avatarDrawables[i].setInfo(currentAccount, chat);
                avatars[i].setForUserOrChat(chat, avatarDrawables[i]);
            } else {
                avatars[i].clearImage();
            }
        }
        if (count != newCount) {
            count = newCount;
            requestLayout();
        }
        setVisibility(count > 0 ? VISIBLE : GONE);
        invalidate();
        return count > 0;
    }

    /** The width taken in the header, 0 without stories. */
    public int getStoriesWidth() {
        return count > 0 ? dp(SIZE_DP + STEP_DP * (count - 1)) : 0;
    }

    private void openStories() {
        if (dialogIds.isEmpty() || fragment.getContext() == null) {
            return;
        }
        fragment.getOrCreateStoryViewer().open(getContext(), null, new ArrayList<>(dialogIds), 0, null, null, this, false);
    }

    @Override
    public boolean findView(long dialogId, int messageId, int storyId, int type, StoryViewer.TransitionViewHolder holder) {
        holder.view = null;
        holder.avatarImage = null;
        holder.storyImage = null;
        holder.drawAbove = null;
        holder.drawClip = null;
        for (int i = 0; i < count; i++) {
            if (shownIds[i] == dialogId) {
                holder.view = this;
                holder.avatarImage = avatars[i];
                holder.params = params[i];
                holder.clipParent = this;
                holder.clipTop = holder.clipBottom = 0;
                holder.alpha = 1;
                return true;
            }
        }
        return false;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(Math.max(1, getStoriesWidth()), dp(46));
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        final float top = (getHeight() - dp(SIZE_DP)) / 2f;
        for (int i = count - 1; i >= 0; i--) {
            final float left = dp(STEP_DP) * i;
            params[i].originalAvatarRect.set(left, top, left + dp(SIZE_DP), top + dp(SIZE_DP));
            canvas.save();
            if (i > 0) {
                // the previous one lies over this one
                clipPath.rewind();
                clipPath.addCircle(left - dp(STEP_DP) + dp(SIZE_DP) / 2f, getHeight() / 2f, dp(SIZE_DP) / 2f + dpf2(1.5f), Path.Direction.CW);
                canvas.clipPath(clipPath, Region.Op.DIFFERENCE);
            }
            StoriesUtilities.drawAvatarWithStory(shownIds[i], canvas, avatars[i], true, params[i]);
            canvas.restore();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        for (int i = 0; i < MAX_AVATARS; i++) {
            avatars[i].onAttachedToWindow();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        for (int i = 0; i < MAX_AVATARS; i++) {
            avatars[i].onDetachedFromWindow();
            params[i].onDetachFromWindow();
        }
    }
}
