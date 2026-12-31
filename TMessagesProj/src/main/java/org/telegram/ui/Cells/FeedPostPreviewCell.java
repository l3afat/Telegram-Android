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
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderNode;
import android.os.Build;

import androidx.annotation.RequiresApi;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FeedAppearance;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.recyclerview.ChatListItemAnimator;

/** The preview of the settings of chats with a post of a channel: how it looks in the feed. Only its lower part is shown. */
@SuppressLint("ViewConstructor")
public class FeedPostPreviewCell extends ThemePreviewMessagesCell {

    private static final int HEIGHT = 240;
    private static final int BOTTOM_MARGIN = 11; // as in the preview of the settings of chats
    private static final long CHANNEL_ID = 1; // of no real channel

    private final ChatMessageCell cell;
    private int postWidth;

    private RenderNode oldReactions, oldComments, oldSideButton;
    private float oldPostY;
    private float progress = 1f;
    private ValueAnimator animator;
    private Runnable pendingAnimation;

    public FeedPostPreviewCell(Context context, INavigationLayout layout, int appearance) {
        super(context, layout, TYPE_FEED_POST);
        cell = getCells()[1];
        setClipToPadding(false); // the post goes on above the preview
        setClipChildren(false); // and out of its new bounds while it changes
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
        cell.setMessageObject(post, null, false, false, false);
        cell.requestLayout();
        requestLayout();
        invalidate();
    }

    /** The post changes as a message in a chat does, see animateMove in {@link org.telegram.ui.recyclerview.ChatListItemAnimator}. */
    public void setAppearance(int appearance) {
        final MessageObject post = cell.getMessageObject();
        if (post == null || post.feedAppearance == appearance) {
            return;
        }
        final ChatMessageTransitionParams params = cell.getTransitionParams();
        final boolean animate = params.wasDraw && isAttachedToWindow() && MessagesController.getGlobalMainSettings().getBoolean("view_animations", true);
        if (!animate) {
            finishAnimation();
            setPost(appearance);
            return;
        }

        // where everything is now, also in the middle of the previous change
        final float fromY = cell.getY();
        final float fromTimeY = cell.feedTimeOffsetY - cell.getFeedTimeShift();
        final boolean hadComments = cell.hasDiscussion;
        final boolean hadSideButton = cell.drawSideButton != 0;
        final float fromCommentAlpha = cell.feedCommentAlpha;
        final float fromSideButtonAlpha = cell.feedSideButtonAlpha;
        final Rect fromBackground = new Rect(params.lastDrawingBackgroundRect);
        final RectF fromImage = new RectF(params.lastDrawingImageX, params.lastDrawingImageY, params.lastDrawingImageX + params.lastDrawingImageW, params.lastDrawingImageY + params.lastDrawingImageH);
        final boolean hidesComments = hadComments && (appearance & FeedAppearance.HIDE_COMMENTS) != 0;
        final boolean hidesSideButton = hadSideButton && (appearance & FeedAppearance.WIDE) != 0;
        final RenderNode reactions = (appearance & FeedAppearance.HIDE_REACTIONS) != 0 && !cell.reactionsLayoutInBubble.isEmpty ?
                record(c -> cell.drawReactionsLayout(c, 1f, null)) : null;
        final RenderNode comments = hidesComments ? record(c -> cell.drawCommentLayout(c, 1f)) : null;
        final RenderNode sideButton = hidesSideButton ? record(cell::drawSideButton) : null;

        finishAnimation();
        setPost(appearance);
        oldReactions = reactions;
        oldComments = comments;
        oldSideButton = sideButton;
        oldPostY = fromY;
        pendingAnimation = () -> animateFrom(fromY, fromTimeY, fromBackground, fromImage,
                hadComments ? fromCommentAlpha : 0f, hadSideButton ? fromSideButtonAlpha : 0f);
    }

    private RenderNode record(Utilities.Callback<Canvas> draw) {
        if (Build.VERSION.SDK_INT < 29 || !isHardwareAccelerated() || cell.getWidth() <= 0 || cell.getHeight() <= 0) {
            return null;
        }
        final RenderNode node = new RenderNode("feedPostPreview");
        node.setPosition(0, 0, cell.getWidth(), cell.getHeight());
        final RecordingCanvas canvas = node.beginRecording(cell.getWidth(), cell.getHeight());
        try {
            draw.run(canvas);
        } finally {
            node.endRecording();
        }
        return node;
    }

    /** After the layout of the changed post. */
    private void animateFrom(float fromY, float fromTimeY, Rect fromBackground, RectF fromImage, float fromCommentAlpha, float fromSideButtonAlpha) {
        final ChatMessageTransitionParams params = cell.getTransitionParams();
        final ImageReceiver image = cell.getPhotoImage();

        final float translationY = fromY - cell.getTop();
        final float timeOffsetY = fromTimeY + cell.getFeedTimeShift();
        final int deltaTop = fromBackground.top - cell.getBackgroundDrawableTop();
        final int deltaBottom = fromBackground.bottom - cell.getBackgroundDrawableBottom();
        final int deltaRight = fromBackground.right - cell.getBackgroundDrawableRight();
        final RectF toImage = new RectF(image.getImageX(), image.getImageY(), image.getImageX2(), image.getImageY2());
        final int[] radius = image.getRoundRadius().clone();

        params.imageChangeBoundsTransition = !toImage.equals(fromImage);
        params.animateToImageX = toImage.left;
        params.animateToImageY = toImage.top;
        params.animateToImageW = toImage.width();
        params.animateToImageH = toImage.height();
        params.animateToRadius = radius;
        params.animateBackgroundBoundsInner = true;
        params.animateBackgroundWidth = deltaRight != 0;
        params.toDeltaRight = deltaRight;
        params.animateChange();
        params.animateChange = true;

        final Utilities.Callback<Float> update = v -> {
            progress = v;
            params.animateChangeProgress = v;
            params.deltaTop = deltaTop * (1f - v);
            params.deltaBottom = deltaBottom * (1f - v);
            params.deltaRight = deltaRight * (1f - v);
            cell.setTranslationY(translationY * (1f - v));
            if (params.imageChangeBoundsTransition) {
                cell.setImageCoords(
                        AndroidUtilities.lerp(fromImage.left, toImage.left, v),
                        AndroidUtilities.lerp(fromImage.top, toImage.top, v),
                        AndroidUtilities.lerp(fromImage.width(), toImage.width(), v),
                        AndroidUtilities.lerp(fromImage.height(), toImage.height(), v)
                );
            }
            cell.feedTimeOffsetY = timeOffsetY * (1f - v);
            cell.feedCommentAlpha = AndroidUtilities.lerp(fromCommentAlpha, 1f, v);
            cell.feedSideButtonAlpha = AndroidUtilities.lerp(fromSideButtonAlpha, 1f, v);
            cell.invalidate();
            invalidate();
        };
        update.run(0f);
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(ChatListItemAnimator.DEFAULT_DURATION);
        animator.setInterpolator(ChatListItemAnimator.DEFAULT_INTERPOLATOR);
        animator.addUpdateListener(a -> update.run((float) a.getAnimatedValue()));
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

    private void finishAnimation() {
        pendingAnimation = null;
        if (animator != null) {
            final ValueAnimator a = animator;
            animator = null;
            a.cancel();
            cell.getTransitionParams().resetAnimation();
        }
        oldReactions = null;
        oldComments = null;
        oldSideButton = null;
        progress = 1f;
        cell.setTranslationY(0);
        cell.feedTimeOffsetY = 0;
        cell.feedCommentAlpha = 1f;
        cell.feedSideButtonAlpha = 1f;
        cell.invalidate();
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
            finishAnimation();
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
        if (pendingAnimation != null) {
            final Runnable start = pendingAnimation;
            pendingAnimation = null;
            start.run();
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        super.dispatchDraw(canvas);
        if (cell.getTransitionParams().animateBackgroundBoundsInner) {
            // while the bubble changes, the list of a chat draws these, see drawChatForegroundElements
            canvas.save();
            canvas.translate(cell.getLeft(), cell.getY());
            canvas.save();
            canvas.translate(0, cell.feedTimeOffsetY);
            cell.drawTime(canvas, 1f, true);
            canvas.restore();
            if (cell.hasNameLayout()) {
                cell.drawNamesLayout(canvas, 1f);
            }
            cell.drawCaptionLayout(canvas, false, 1f);
            cell.drawReactionsLayout(canvas, 1f, null);
            cell.drawReactionsLayoutOverlay(canvas, 1f);
            canvas.restore();
        }
        if (Build.VERSION.SDK_INT >= 29 && canvas.isHardwareAccelerated()) {
            drawOld(canvas, oldReactions);
            drawOld(canvas, oldComments);
            drawOld(canvas, oldSideButton);
        }
        canvas.restore();
    }

    /** What the post doesn't have any more leaves faster than the rest comes to its place. */
    @RequiresApi(29)
    private void drawOld(Canvas canvas, RenderNode node) {
        final float alpha = 1f - progress * 2f;
        if (node == null || alpha <= 0f) {
            return;
        }
        node.setAlpha(alpha);
        canvas.save();
        canvas.translate(cell.getLeft(), oldPostY);
        canvas.drawRenderNode(node);
        canvas.restore();
    }
}
