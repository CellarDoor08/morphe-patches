/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3516
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import androidx.annotation.Nullable;

import app.morphe.extension.reddit.settings.Settings;

@SuppressWarnings("unused")
public final class FeedMediaMaxHeightPatch {

    private static final float DEFAULT_RATIO = 1.33f;
    private static final float RATIO_EPSILON = 0.001f;
    private static final float MIN_RATIO = 0.25f;
    private static final float MAX_RATIO = 5f;
    /**
     * Upper bound on the pixel height passed to image decoding, keeping very tall images crisp
     * while staying within safe GPU texture limits. Layout height is still governed by aspect ratio.
     */
    private static final int MAX_IMAGE_DECODE_HEIGHT_PX = 4096;

    /**
     * @return If this patch was included during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false;  // Modified during patching.
    }

    /**
     * @return If the fit-without-cropping and extra height-cap hooks were applied during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isFitWithoutCroppingSupported() {
        return false;  // Modified during patching.
    }

    @SuppressWarnings("SameReturnValue")
    @Nullable
    private static Object getFitContentScale() {
        return null;  // Modified during patching.
    }

    @SuppressWarnings("SameReturnValue")
    @Nullable
    private static Object getNoCropStrategy() {
        return null;  // Modified during patching.
    }

    /**
     * Injection point.
     *
     * @return Maximum height to width ratio of media.
     */
    public static float getMaxHeightRatio() {
        if (OneCardFeedPatch.isEnabled()) {
            return MAX_RATIO;
        }
        return Math.max(MIN_RATIO, Math.min(Settings.FEED_MEDIA_MAX_HEIGHT.get(), MAX_RATIO));
    }

    /**
     * Injection point.
     *
     * @return Maximum height of media, in pixels.
     */
    public static int getMaxHeight(int width) {
        return (int) (width * getMaxHeightRatio());
    }

    private static boolean isCustomMaxHeight() {
        return Math.abs(getMaxHeightRatio() - DEFAULT_RATIO) > RATIO_EPSILON;
    }

    private static boolean isFitWithoutCroppingEnabled() {
        return isFitWithoutCroppingSupported()
                && (Settings.FEED_MEDIA_FIT.get() || OneCardFeedPatch.isEnabled());
    }

    /**
     * Injection point.
     *
     * @return If feed images and videos should be sized by aspect ratio from their actual card
     * width instead of a fixed height derived from the window width.
     */
    public static boolean shouldUseAspectRatioSizing() {
        return isCustomMaxHeight() || isFitWithoutCroppingEnabled();
    }

    /**
     * Injection point. Disables Reddit's wide-screen media height cap (64% of window height,
     * at most 540dp) when the user has configured a custom max height ratio.
     */
    public static boolean shouldApplyLargeScreenCap(boolean original) {
        return original && !isCustomMaxHeight();
    }

    /**
     * Injection point. Keeps feed images on the aspect-ratio path instead of Reddit's
     * wide-screen tall-image branch, which clears the max ratio and drops rounded corners.
     */
    public static boolean shouldUseTallImageFallback(boolean original) {
        return original && !shouldUseAspectRatioSizing();
    }

    /**
     * Injection point. Overrides Reddit's per-feed max height-to-width ratio (including the
     * edge-to-edge home feed experiment's 1.25 and 1.33 caps) and enables aspect-ratio sizing.
     */
    @Nullable
    public static Float getFeedMediaStyleMaxRatio(@Nullable Float original) {
        if (!shouldUseAspectRatioSizing()) {
            return original;
        }
        return getMaxHeightRatio();
    }

    /**
     * Injection point. Raises the single-screen height cap used when sizing and decoding tall
     * feed images, bounded by {@link #MAX_IMAGE_DECODE_HEIGHT_PX}.
     */
    public static int getMaxImageHeightPx(int screenHeight, int mediaWidth) {
        if (!isCustomMaxHeight()) {
            return screenHeight;
        }
        final int desired = Math.max(screenHeight, getMaxHeight(mediaWidth));
        return Math.min(desired, MAX_IMAGE_DECODE_HEIGHT_PX);
    }

    /**
     * Injection point. Removes the single-screen max height on the legacy feed image container
     * when a custom max height ratio is set.
     */
    public static float getLegacyContainerMaxHeightDp(float originalDp) {
        return isCustomMaxHeight() ? Float.POSITIVE_INFINITY : originalDp;
    }

    /**
     * Injection point. Replaces crop or fill-width scaling with ContentScale.Fit when
     * fit-without-cropping is enabled.
     */
    public static Object getContentScale(Object original) {
        if (!isFitWithoutCroppingEnabled()) {
            return original;
        }
        Object fit = getFitContentScale();
        return fit != null ? fit : original;
    }

    /**
     * Injection point. Skips bitmap-level top/center cropping when aspect-ratio sizing or
     * fit-without-cropping is active, so images are not pre-cropped to the window dimensions
     * before Compose lays them out.
     */
    public static Object getImageCropStrategy(Object original) {
        if (!shouldUseAspectRatioSizing()) {
            return original;
        }
        Object none = getNoCropStrategy();
        return none != null ? none : original;
    }
}
