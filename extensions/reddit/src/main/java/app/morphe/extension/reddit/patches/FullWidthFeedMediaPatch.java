/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3516
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import android.content.res.Resources;

import app.morphe.extension.reddit.settings.Settings;

@SuppressWarnings("unused")
public final class FullWidthFeedMediaPatch {

    /**
     * Implemented by the content props of the post details during patching.
     */
    public interface PostContentProps {
        Object patch_getPostContent();
    }

    /**
     * Implemented by GIF and video post content during patching.
     */
    public interface VideoContent {
    }

    /**
     * @return If this patch was included during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false;  // Modified during patching.
    }

    /**
     * @return If the app version supports keeping rounded corners on full width media.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isRoundedCornersSupported() {
        return false;  // Modified during patching.
    }

    /**
     * Injection point.
     *
     * @return If full width feed media is enabled.
     */
    public static boolean isFullWidthEnabled() {
        return Settings.FULL_WIDTH_FEED_MEDIA.get() || OneCardFeedPatch.shouldStripFeedMediaChrome();
    }

    /**
     * @return If full width media should also strip rounded corners and their outline.
     */
    private static boolean shouldRemoveRoundedCorners() {
        if (OneCardFeedPatch.shouldStripFeedMediaChrome()) return true;
        if (!Settings.FULL_WIDTH_FEED_MEDIA.get()) return false;
        return !(isRoundedCornersSupported() && Settings.FULL_WIDTH_FEED_MEDIA_ROUNDED_CORNERS.get());
    }

    /**
     * Injection point.
     * <p>
     * Whether media should keep its side padding and inset width.
     */
    public static boolean isMediaInsetEnabled(boolean original) {
        return original && !isFullWidthEnabled();
    }

    /**
     * Injection point.
     * <p>
     * Used on Reddit's combined inset-and-shape flags. On supported versions, side padding
     * and inset width are stripped separately, so keeping this flag enabled preserves
     * rounded corners only on media that was originally inset.
     */
    public static boolean isMediaShapeEnabled(boolean original) {
        return original && !shouldRemoveRoundedCorners();
    }

    /**
     * Injection point.
     * <p>
     * Media height is computed for the screen width minus this inset (in pixels).
     */
    public static int getMediaInset(int original) {
        return isFullWidthEnabled() ? 0 : original;
    }

    /**
     * Injection point.
     * <p>
     * Side padding of inset media, in dp.
     */
    public static float getMediaSidePadding(float original) {
        return isFullWidthEnabled() ? 0 : original;
    }

    /**
     * Injection point.
     * <p>
     * Clips media with rounded corners and an outline.
     */
    public static Object applyMediaShape(Object modifier) {
        return shouldRemoveRoundedCorners() ? modifier : applyOriginalMediaShape(modifier);
    }

    /**
     * @return The modifier, clipped with rounded corners and an outline.
     */
    public static Object applyOriginalMediaShape(Object modifier) {
        return modifier;  // Modified during patching.
    }

    /**
     * Injection point.
     * <p>
     * Clips embedded media with rounded corners and an outline.
     */
    public static Object applyEmbedMediaShape(Object modifier, Object inspectorInfo, Object factory) {
        return shouldRemoveRoundedCorners()
                ? modifier
                : applyOriginalEmbedMediaShape(modifier, inspectorInfo, factory);
    }

    /**
     * @return The modifier, clipped with rounded corners and an outline.
     */
    public static Object applyOriginalEmbedMediaShape(Object modifier, Object inspectorInfo, Object factory) {
        return modifier;  // Modified during patching.
    }

    /**
     * Injection point.
     * <p>
     * The post details pad videos at the sides, with the rest of the post content.
     */
    public static boolean isPostContentInset(boolean original, Object props) {
        if (!original || !Settings.FULL_WIDTH_FEED_MEDIA.get()) return original;
        return !(((PostContentProps) props).patch_getPostContent() instanceof VideoContent);
    }

    /**
     * Injection point.
     * <p>
     * Display width of a video in the post details, in pixels.
     */
    public static int getPostVideoWidth(int width) {
        if (!Settings.FULL_WIDTH_FEED_MEDIA.get() || width <= 0) return width;
        return Resources.getSystem().getDisplayMetrics().widthPixels;
    }

    /**
     * Injection point.
     * <p>
     * Display height of a video in the post details, in pixels, scaled to the full width.
     */
    public static int getPostVideoHeight(int width, int height) {
        if (!Settings.FULL_WIDTH_FEED_MEDIA.get() || width <= 0 || height <= 0) return height;
        return (int) ((long) height * getPostVideoWidth(width) / width);
    }
}
