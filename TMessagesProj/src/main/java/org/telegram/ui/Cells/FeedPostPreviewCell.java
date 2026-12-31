package org.telegram.ui.Cells;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.os.Build;

import org.telegram.messenger.FeedAppearance;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.Components.CubicBezierInterpolator;

/** The preview of the settings of chats with a post of a channel: how it looks in the feed. Only its lower part is shown. */
@SuppressLint("ViewConstructor")
public class FeedPostPreviewCell extends ThemePreviewMessagesCell {

    private static final int HEIGHT = 240;
    private static final int BOTTOM_MARGIN = 11; // as in the preview of the settings of chats
    private static final long CHANNEL_ID = 1; // of no real channel

    private final ChatMessageCell cell;
    private int postWidth;

    private RenderNode oldPost;
    private float progress = 1f;
    private ValueAnimator animator;

    public FeedPostPreviewCell(Context context, INavigationLayout layout, int appearance) {
        super(context, layout, TYPE_FEED_POST);
        cell = getCells()[1];
        setPost(appearance);
    }

    static MessageObject createPost(int currentAccount) {
        final TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = 1;
        message.date = (int) (System.currentTimeMillis() / 1000) - 60 * 60;
        message.message = getString(R.string.FeedAppearancePost);
        message.dialog_id = -CHANNEL_ID;
        message.peer_id = new TLGen_Peer_peerChannel();
        message.peer_id.channel_id = CHANNEL_ID;
        message.from_id = message.peer_id;
        message.post = true;
        message.views = 1961;
        message.flags = TLRPC.MESSAGE_FLAG_HAS_FROM_ID | TLRPC.MESSAGE_FLAG_HAS_MEDIA | TLRPC.MESSAGE_FLAG_HAS_VIEWS;

        final TLRPC.TL_photo photo = new TLRPC.TL_photo();
        photo.file_reference = new byte[0];
        photo.date = message.date;
        final TLRPC.TL_photoSize_layer127 size = new TLRPC.TL_photoSize_layer127(); // the size of R.drawable.feed_preview_earth
        size.type = "y";
        size.w = 1280;
        size.h = 800;
        size.location = new TLRPC.TL_fileLocationToBeDeprecated();
        photo.sizes.add(size);
        message.media = new TLRPC.TL_messageMediaPhoto();
        message.media.flags |= 3;
        message.media.photo = photo;

        message.reactions = new TLGen_MessageReactions_messageReactions();
        message.reactions.results.add(createReaction(new TLRPC.TL_reactionPaid(), 0));
        final TLRPC.TL_reactionEmoji heart = new TLRPC.TL_reactionEmoji();
        heart.emoticon = "\u2764";
        message.reactions.results.add(createReaction(heart, 2));

        message.replies = new TLGen_MessageReplies_messageReplies();
        message.replies.comments = true;
        message.replies.channel_id = CHANNEL_ID + 1;

        final MessageObject post = new MessageObject(currentAccount, message, true, false);
        post.feedPreview = true;
        post.useCustomPhoto = true;
        post.mediaExists = true;
        return post;
    }

    private static TLRPC.ReactionCount createReaction(TLRPC.Reaction reaction, int count) {
        final TLRPC.TL_reactionCount result = new TLRPC.TL_reactionCount();
        result.reaction = reaction;
        result.count = count;
        return result;
    }

    private void setPost(int appearance) {
        final MessageObject post = cell.getMessageObject();
        post.setFeedAppearance(appearance);
        cell.hasDiscussion = (appearance & FeedAppearance.HIDE_COMMENTS) == 0;
        cell.forceResetMessageObject();
        cell.requestLayout();
        requestLayout();
        invalidate();
    }

    public void setAppearance(int appearance) {
        final MessageObject post = cell.getMessageObject();
        if (post == null || post.feedAppearance == appearance) {
            return;
        }
        finishAnimation();
        if (Build.VERSION.SDK_INT >= 29 && isHardwareAccelerated() && cell.getWidth() > 0 && cell.getHeight() > 0 && MessagesController.getGlobalMainSettings().getBoolean("view_animations", true)) {
            oldPost = new RenderNode("feedPostPreview");
            oldPost.setPosition(0, 0, cell.getWidth(), cell.getHeight());
            oldPost.setTranslationX(cell.getLeft());
            oldPost.setTranslationY(cell.getTop());
            final RecordingCanvas canvas = oldPost.beginRecording(cell.getWidth(), cell.getHeight());
            try {
                cell.draw(canvas);
            } finally {
                oldPost.endRecording();
            }
            progress = 0f;
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(320);
            animator.setInterpolator(CubicBezierInterpolator.EASE_OUT);
            animator.addUpdateListener(a -> {
                progress = (float) a.getAnimatedValue();
                invalidate();
            });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (animator == animation) {
                        finishAnimation();
                    }
                }
            });
            animator.start();
        }
        setPost(appearance);
    }

    private void finishAnimation() {
        if (animator != null) {
            final ValueAnimator a = animator;
            animator = null;
            a.cancel();
        }
        oldPost = null;
        progress = 1f;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        finishAnimation();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int width = MeasureSpec.getSize(widthMeasureSpec);
        if (postWidth != width) {
            postWidth = width;
            cell.setParentViewSize(width, dp(HEIGHT));
            cell.getMessageObject().parentWidth = width;
            cell.getMessageObject().resetLayout();
            cell.forceResetMessageObject();
        }
        cell.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        setMeasuredDimension(width, dp(HEIGHT));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        final int bottom = b - t - dp(BOTTOM_MARGIN);
        cell.layout(0, bottom - cell.getMeasuredHeight(), cell.getMeasuredWidth(), bottom);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        if (Build.VERSION.SDK_INT >= 29 && oldPost != null && canvas.isHardwareAccelerated()) {
            // the old post stays whole until the new one is there, so the wallpaper never shows through both
            canvas.saveLayerAlpha(0, 0, getWidth(), getHeight(), (int) (255 * Math.min(1f, progress * 2f)));
            super.dispatchDraw(canvas);
            canvas.restore();
            oldPost.setAlpha(Math.min(1f, (1f - progress) * 2f));
            canvas.drawRenderNode(oldPost);
        } else {
            super.dispatchDraw(canvas);
        }
        canvas.restore();
    }
}
