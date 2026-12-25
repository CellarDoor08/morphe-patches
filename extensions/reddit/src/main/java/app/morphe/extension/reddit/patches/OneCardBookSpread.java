/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import app.morphe.extension.reddit.utils.ComposeUtils;
import app.morphe.extension.shared.Logger;
import kotlin.jvm.functions.Function1;

/**
 * Two-column "Book-Spread" layout for {@link OneCardFeedPatch} on wide horizontal screens
 * (such as an unfolded foldable in landscape).
 * <p>
 * Places the post's glowing hero (uncropped media, text card, or link card) vertically centered
 * on the left page, and places the author header, title/caption, up to two top-comment cards, and
 * Like/Save footer vertically centered on the right page, separated by a faint center hairline.
 * <p>
 * Whenever the window or actual measured post width is too narrow — or splitting would noticeably
 * shrink a wide photo or video — layout falls back cleanly to the stacked {@code Column}.
 */
@SuppressWarnings("unused")
public final class OneCardBookSpread {

    // region Patch interfaces (added to obfuscated Compose classes during patching).

    /**
     * Compose MeasureScope.
     */
    public interface MeasureScopeAccess {
        Object patch_layout(int width, int height, Function1<?, ?> placementBlock);
    }

    /**
     * Compose Measurable.
     */
    public interface MeasurableAccess {
        PlaceableAccess patch_measure(int minWidth, int maxWidth, int minHeight, int maxHeight);
    }

    /**
     * Compose Placeable.
     */
    public interface PlaceableAccess {
        int patch_getWidth();

        int patch_getHeight();
    }

    /**
     * Compose Placeable.PlacementScope.
     */
    public interface PlacementScopeAccess {
        void patch_place(Object placeable, int x, int y);
    }

    /**
     * Compose ColumnMeasurePolicy, used to delegate back to the stacked layout when needed.
     */
    public interface MeasurePolicyAccess {
        Object patch_measure(Object scope, List<?> measurables, long constraints);
    }

    // endregion

    /**
     * User-selectable Book-Spread layout modes for wide horizontal screens.
     */
    public enum BookSpreadMode {
        OFF,
        AUTO,
        ALWAYS
    }

    // region Slot roles and layout constants.

    static final byte SLOT_LEFT = 0;
    static final byte SLOT_RIGHT_TOP = 1;
    static final byte SLOT_RIGHT_BOTTOM = 2;

    /**
     * The only allowed left/right Book-Spread split ratios: 25/75, 40/60, 50/50, 60/40, and 75/25.
     */
    static final float[] SPLIT_RATIOS = { 0.25f, 0.40f, 0.50f, 0.60f, 0.75f };

    static final float MIN_WIDTH_DP = 720f;
    static final float MIN_WINDOW_HEIGHT_DP = 500f;
    static final float MIN_PAGE_HEIGHT_DP = 320f;
    static final float MAX_GLOW_SPREAD_DP = 44f;

    private static final float MIN_CARD_HERO_WIDTH_DP = 240f;
    private static final float MIN_MEDIA_HERO_WIDTH_DP = 100f;
    private static final float MIN_READABLE_COMMENT_WIDTH_DP = 290f;
    private static final float MIN_CARD_WIDE_COMMENT_WIDTH_DP = 315f;
    private static final float AUTO_MIN_COMMENT_WIDTH_FLOOR_DP = 310f;
    private static final float AUTO_MIN_COMMENT_WIDTH_WIDE_DP = 410f;
    private static final float AUTO_MIN_COMMENT_WIDTH_FRACTION = 0.43f;
    private static final float DEFAULT_SPLIT_RATIO = 0.50f;
    private static final float WIDE_CARD_SPLIT_RATIO = 0.60f;
    private static final float MEDIA_FIT_TOLERANCE = 0.92f;

    // Combined with SIDE_MARGIN_DP (16dp) inside the hero Box and Reddit's own 16dp section padding
    // on the right, these give a 16dp minimum left margin (matching stacked mode), 20dp right
    // margin, and 24dp from the spine to right-pane text while keeping the glow unclipped and clear
    // of the spine hairline.
    private static final float SPINE_GLOW_GAP_DP = 4f;
    private static final float SPLIT_GLOW_EDGE_GAP_DP = 0f;
    private static final float SPINE_RIGHT_GAP_DP = 8f;
    private static final float RIGHT_OUTER_INSET_DP = 4f;
    private static final float SPINE_VERTICAL_INSET_DP = 18f;

    private static final float LEFT_HERO_GAP_DP = 6f;
    private static final float LEFT_COMPACT_GAP_DP = 2f;
    private static final float RIGHT_GROUP_GAP_DP = 8f;
    private static final float RIGHT_COMPACT_GAP_DP = 4f;
    private static final float RIGHT_NO_COMMENT_GAP_DP = 14f;

    // In Auto mode, only portrait media (<= 4:5 / 0.85) uses Book-Spread so square and landscape
    // media stay full-width stacked; Always mode splits every post using the best discrete ratio.
    static final float MAX_MEDIA_SPLIT_ASPECT_RATIO = 0.85f;
    private static final float MIN_MEDIA_SCALE_VS_STACKED = 0.90f;
    private static final float MIN_SPLIT_VERTICAL_FILL = 0.55f;
    private static final float ESTIMATED_STACKED_CHROME_DP = 152f;
    private static final float MEASURE_WIDTH_TOLERANCE_DP = 2f;
    private static final float MEASURE_HEIGHT_PAD_ALLOWANCE_DP = 24f;
    private static final float DRAW_WIDTH_TOLERANCE_PX = 4f;
    private static final int MAX_SPLIT_LAYOUTS = 300;

    // endregion

    // region Geometry records and active split cache (main thread).

    record SplitGeometry(
            int leftStartX,
            int leftMeasureWidth,
            int spineX,
            int rightStartX,
            int rightMeasureWidth,
            int commentLeft,
            int commentRight
    ) {
    }

    /**
     * Exact pixel coordinates of a post's most recent Book-Spread layout, in the post Column's
     * inner content space (offset vertically by {@code topPadPx} inside the outer post Box).
     */
    record SplitLayout(
            int measuredWidth,
            int measuredHeight,
            int topPadPx,
            int spineX,
            int spineTop,
            int spineBottom,
            int rightStartX,
            int commentLeft,
            int commentRight,
            int commentBandTop,
            int commentBandBottom,
            int footerLocalTop,
            int reservedCommentPx
    ) {
    }

    record RightPanePlacement(
            int commentBandTop,
            int commentBandBottom,
            int footerLocalTop,
            int reservedCommentPx
    ) {
    }

    private static final Map<String, SplitLayout> activeLayouts =
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SplitLayout> eldest) {
                    return size() > MAX_SPLIT_LAYOUTS;
                }
            };

    private OneCardBookSpread() {
    }

    static void clearSplitLayout(@Nullable String postKey) {
        String fullId = OneCardTopComment.normalizeFullId(postKey);
        if (fullId != null && activeLayouts.remove(fullId) != null) {
            AmbientCardLight.requestRedraw();
        }
    }

    private static void recordSplitLayout(@Nullable String fullId, SplitLayout layout) {
        if (fullId == null) {
            return;
        }
        SplitLayout previous = activeLayouts.put(fullId, layout);
        if (!layout.equals(previous)) {
            AmbientCardLight.requestRedraw();
        }
    }

    /**
     * @return The active {@link SplitLayout} for {@code postKey} if it matches the currently drawn
     *         card width (ignoring stale layouts for one frame during rotation), or {@code null}.
     */
    @Nullable
    static SplitLayout getActiveSplitLayout(@Nullable String postKey, float cardWidthPx) {
        if (!OneCardFeedPatch.isEnabled() || !OneCardFeedPatch.isBookSpreadEnabled()) {
            return null;
        }
        String fullId = OneCardTopComment.normalizeFullId(postKey);
        if (fullId == null) {
            return null;
        }
        SplitLayout layout = activeLayouts.get(fullId);
        if (layout == null || Math.abs(cardWidthPx - layout.measuredWidth()) > DRAW_WIDTH_TOLERANCE_PX) {
            return null;
        }
        return layout;
    }

    // endregion

    // region Eligibility and geometry math.

    /**
     * @return True only on a genuinely wide, horizontal, unfolded-height window (rejecting folded
     *         cover screens in both orientations, unfolded portrait, and narrow split-screen panes).
     */
    static boolean isWindowEligible(float windowWidthDp, float windowHeightDp,
                                    float feedWidthDp, float pageHeightDp) {
        return windowWidthDp > windowHeightDp
                && windowHeightDp >= MIN_WINDOW_HEIGHT_DP
                && feedWidthDp >= MIN_WIDTH_DP
                && pageHeightDp >= MIN_PAGE_HEIGHT_DP;
    }

    private static float computeRightClearanceDp(float spreadDp) {
        return Math.max(OneCardFeedPatch.SIDE_MARGIN_DP, Math.max(0f, spreadDp) + SPINE_GLOW_GAP_DP);
    }

    /**
     * @return Usable height (in dp) for the left-pane hero inside a Book-Spread page of height
     *         {@code pageHeightDp}, after subtracting Column edge padding and glow clearance.
     */
    static float computeSplitAvailHeroHeightDp(float pageHeightDp, float spreadDp,
                                               float columnTopPadDp, float columnBottomPadDp) {
        final float innerH = Math.max(1f, pageHeightDp - columnTopPadDp - columnBottomPadDp);
        final float splitGlowVertical = computeSplitHeroPadDp(spreadDp, columnTopPadDp)
                + computeSplitHeroPadDp(spreadDp, columnBottomPadDp);
        return Math.max(1f, innerH - splitGlowVertical);
    }

    /**
     * @return Minimum inner text/comment width (in dp) enforced when picking a split ratio:
     *         {@code 290dp} (~7-8 words/line) in {@link BookSpreadMode#ALWAYS}, and a wider
     *         {@code 310-410dp} target in {@link BookSpreadMode#AUTO}.
     */
    static float getMinCommentWidthDp(BookSpreadMode mode, float feedWidthDp) {
        if (mode == BookSpreadMode.AUTO) {
            return Math.min(AUTO_MIN_COMMENT_WIDTH_WIDE_DP,
                    Math.max(AUTO_MIN_COMMENT_WIDTH_FLOOR_DP, feedWidthDp * AUTO_MIN_COMMENT_WIDTH_FRACTION));
        }
        return MIN_READABLE_COMMENT_WIDTH_DP;
    }

    private static float computeLeftHeroWidthDp(float leftFraction, float feedWidthDp, float spreadDp) {
        return feedWidthDp * leftFraction - OneCardFeedPatch.SIDE_MARGIN_DP - computeRightClearanceDp(spreadDp);
    }

    private static float computeRightTextWidthDp(float leftFraction, float feedWidthDp) {
        final float rightChromeDp = SPINE_RIGHT_GAP_DP + RIGHT_OUTER_INSET_DP + OneCardFeedPatch.SIDE_MARGIN_DP * 2f;
        return feedWidthDp - feedWidthDp * leftFraction - rightChromeDp;
    }

    private static boolean isSplitRatioValid(float leftFraction, float feedWidthDp, float spreadDp,
                                             boolean isCardHero, float minRightTextDp) {
        final float minHeroDp = isCardHero ? MIN_CARD_HERO_WIDTH_DP : MIN_MEDIA_HERO_WIDTH_DP;
        return computeLeftHeroWidthDp(leftFraction, feedWidthDp, spreadDp) >= minHeroDp + MEASURE_WIDTH_TOLERANCE_DP
                && computeRightTextWidthDp(leftFraction, feedWidthDp) >= minRightTextDp + MEASURE_WIDTH_TOLERANCE_DP;
    }

    private static int collectValidRatios(float[] outRatios, float feedWidthDp, float spreadDp,
                                          boolean isCardHero, float minRightTextDp) {
        int count = 0;
        for (float ratio : SPLIT_RATIOS) {
            if (isSplitRatioValid(ratio, feedWidthDp, spreadDp, isCardHero, minRightTextDp)) {
                outRatios[count++] = ratio;
            }
        }
        return count;
    }

    private static float pickClosestRatio(float[] ratios, int count, float target) {
        float best = ratios[0];
        float bestDiff = Math.abs(best - target);
        for (int i = 1; i < count; i++) {
            float diff = Math.abs(ratios[i] - target);
            if (diff < bestDiff) {
                best = ratios[i];
                bestDiff = diff;
            }
        }
        return best;
    }

    private static float computeVisibleMediaWidthDp(float leftFraction, float feedWidthDp,
                                                    float availHeroHeightDp, float spreadDp,
                                                    float mediaAspectRatio) {
        final float leftHeroW = computeLeftHeroWidthDp(leftFraction, feedWidthDp, spreadDp);
        return Math.min(leftHeroW, availHeroHeightDp * mediaAspectRatio);
    }

    /**
     * Picks the best Book-Spread split ratio strictly from {@link #SPLIT_RATIOS}
     * ({@code 25/75}, {@code 40/60}, {@code 50/50}, {@code 60/40}, {@code 75/25}):
     * <ul>
     *   <li>Rejects any ratio that would squeeze right-side text below readable line width
     *       (for example, {@code 75/25} is skipped on Z Fold 8 and used only on wide tablets).</li>
     *   <li>For media posts, picks the tightest valid left ratio that still displays at least 92%
     *       of the maximum visible media width, maximizing both image clarity and reading width
     *       without leaving wasted black sidebars.</li>
     *   <li>For text and link cards (in {@link BookSpreadMode#ALWAYS}), uses {@code 60/40} when
     *       right comments stay spacious ({@code >= 315dp}), and {@code 50/50} for compact
     *       title-only posts or narrower windows.</li>
     * </ul>
     */
    static float getLeftFraction(BookSpreadMode mode, boolean isCardHero, boolean isCompactCardHero,
                                 float mediaAspectRatio, float feedWidthDp,
                                 float availHeroHeightDp, float spreadDp) {
        if (feedWidthDp <= 0f) {
            return DEFAULT_SPLIT_RATIO;
        }
        final float[] valid = new float[SPLIT_RATIOS.length];
        int validCount = collectValidRatios(
                valid, feedWidthDp, spreadDp, isCardHero, getMinCommentWidthDp(mode, feedWidthDp));
        if (validCount == 0 && mode == BookSpreadMode.AUTO) {
            validCount = collectValidRatios(
                    valid, feedWidthDp, spreadDp, isCardHero, MIN_READABLE_COMMENT_WIDTH_DP);
        }
        if (validCount == 0) {
            return DEFAULT_SPLIT_RATIO;
        }

        if (isCardHero) {
            if (!isCompactCardHero) {
                for (int i = 0; i < validCount; i++) {
                    if (valid[i] == WIDE_CARD_SPLIT_RATIO
                            && computeRightTextWidthDp(WIDE_CARD_SPLIT_RATIO, feedWidthDp) >= MIN_CARD_WIDE_COMMENT_WIDTH_DP) {
                        return WIDE_CARD_SPLIT_RATIO;
                    }
                }
            }
            return pickClosestRatio(valid, validCount, DEFAULT_SPLIT_RATIO);
        }

        if (mediaAspectRatio <= 0f || availHeroHeightDp <= 0f) {
            return pickClosestRatio(valid, validCount, DEFAULT_SPLIT_RATIO);
        }

        float maxVisibleW = 0f;
        for (int i = 0; i < validCount; i++) {
            float w = computeVisibleMediaWidthDp(
                    valid[i], feedWidthDp, availHeroHeightDp, spreadDp, mediaAspectRatio);
            if (w > maxVisibleW) {
                maxVisibleW = w;
            }
        }

        // Valid ratios are sorted ascending (0.25 -> 0.75): pick the smallest left pane that still
        // shows >= 92% of the largest visible media width so no black space is wasted on the left.
        final float thresholdW = maxVisibleW * MEDIA_FIT_TOLERANCE;
        for (int i = 0; i < validCount; i++) {
            float w = computeVisibleMediaWidthDp(
                    valid[i], feedWidthDp, availHeroHeightDp, spreadDp, mediaAspectRatio);
            if (w >= thresholdW) {
                return valid[i];
            }
        }
        return valid[validCount - 1];
    }

    /**
     * Vertical padding for the left-pane hero inside the already-padded post Column. Because no
     * header or title sits above or below the hero in Book-Spread, the Column's own edge padding
     * counts toward the ambient glow's clearance so the glow stays unclipped inside the outer Box
     * and clear of the bottom dock without wasting vertical media space.
     */
    static float computeSplitHeroPadDp(float spreadDp, float columnPadDp) {
        final float needed = Math.max(0f, spreadDp) + SPLIT_GLOW_EDGE_GAP_DP;
        return Math.max(0f, needed - Math.max(0f, columnPadDp));
    }

    /**
     * Decides whether a media post should use Book-Spread in {@link BookSpreadMode#AUTO} without
     * shrinking the image/video or cramping the right text column. Only portrait media
     * ({@code <= 0.85}) splits side-by-side in Auto; square and landscape media stay full-width
     * stacked. Uses {@code stablePageHeightDp} (with collapsible bars hidden) so hiding or showing
     * the top or bottom bar never flips the same post between split and stacked.
     */
    static boolean shouldSplitMedia(float aspectRatio, float feedWidthDp, float stablePageHeightDp,
                                    float spreadDp, float glowTopGapDp, float glowBottomGapDp,
                                    float columnTopPadDp, float columnBottomPadDp) {
        if (aspectRatio <= 0f || aspectRatio > MAX_MEDIA_SPLIT_ASPECT_RATIO) {
            // Keep unknown, square, and landscape media full-width stacked in Auto mode.
            return false;
        }
        final float safeSpread = Math.max(0f, spreadDp);
        final float sideMargin = OneCardFeedPatch.SIDE_MARGIN_DP;
        final float splitAvailH = computeSplitAvailHeroHeightDp(
                stablePageHeightDp, safeSpread, columnTopPadDp, columnBottomPadDp);
        final float leftFraction = getLeftFraction(
                BookSpreadMode.AUTO, false, false, aspectRatio, feedWidthDp, splitAvailH, safeSpread);
        final float splitHeroW = computeLeftHeroWidthDp(leftFraction, feedWidthDp, safeSpread);
        if (splitHeroW < MIN_MEDIA_HERO_WIDTH_DP) {
            return false;
        }

        final float innerH = Math.max(1f, stablePageHeightDp - columnTopPadDp - columnBottomPadDp);
        final float stackedGlowVertical = safeSpread * 2f + glowTopGapDp + glowBottomGapDp;
        final float stackedAvailW = Math.max(1f, feedWidthDp - sideMargin * 2f);
        final float stackedAvailH = Math.max(1f, innerH - ESTIMATED_STACKED_CHROME_DP - stackedGlowVertical);

        final float stackedFitW = Math.min(stackedAvailW, stackedAvailH * aspectRatio);
        final float splitFitW = Math.min(splitHeroW, splitAvailH * aspectRatio);
        final float splitVerticalFill = (splitFitW / aspectRatio) / splitAvailH;
        return splitFitW >= stackedFitW * MIN_MEDIA_SCALE_VS_STACKED
                && splitVerticalFill >= MIN_SPLIT_VERTICAL_FILL;
    }

    /**
     * Computes exact horizontal split bounds in pixels, or {@code null} if either page would be
     * too cramped to stay readable. When a narrow portrait hero has spare width on the left page,
     * {@code leftStartX} shifts right up to {@code leftExtraRightPx} so the hero is centered at
     * {@code spineX / 2} with an unclipped glow on both sides; wider media smoothly reclaims that
     * inset down to {@code 0} so it never loses a pixel of width.
     */
    @Nullable
    static SplitGeometry computeSplitGeometry(int totalWidthPx, int totalHeightPx, float density,
                                              float leftFraction, float spreadDp,
                                              boolean isCardHero, float naturalHeroWidthDp) {
        if (density <= 0f || totalWidthPx <= 0 || totalHeightPx <= 0) {
            return null;
        }
        final float totalWidthDp = totalWidthPx / density;
        if (totalWidthDp < MIN_WIDTH_DP - MEASURE_WIDTH_TOLERANCE_DP
                || totalHeightPx / density < MIN_PAGE_HEIGHT_DP - MEASURE_HEIGHT_PAD_ALLOWANCE_DP) {
            return null;
        }

        final float sideMarginDp = OneCardFeedPatch.SIDE_MARGIN_DP;
        final float minHeroWidthDp = isCardHero ? MIN_CARD_HERO_WIDTH_DP : MIN_MEDIA_HERO_WIDTH_DP;
        final int sideMarginPx = Math.round(sideMarginDp * density);
        final int spineX = Math.round(totalWidthPx * leftFraction);

        // Hero boxes already carry SIDE_MARGIN_DP on both sides; add only the extra clearance
        // needed so the ambient glow finishes cleanly before the center spine hairline.
        final float rightClearanceDp = computeRightClearanceDp(spreadDp);
        final int leftExtraRightPx = Math.round((rightClearanceDp - sideMarginDp) * density);
        final int maxHeroAtZeroPx = spineX - leftExtraRightPx - sideMarginPx * 2;
        final int leftStartX = computeLeftStartX(
                isCardHero, naturalHeroWidthDp, minHeroWidthDp, maxHeroAtZeroPx, leftExtraRightPx, density);
        final int leftMeasureWidth = spineX - leftStartX - leftExtraRightPx;
        final int heroWidthPx = leftMeasureWidth - sideMarginPx * 2;

        final int rightStartX = spineX + Math.round(SPINE_RIGHT_GAP_DP * density);
        final int rightEndX = totalWidthPx - Math.round(RIGHT_OUTER_INSET_DP * density);
        final int rightMeasureWidth = rightEndX - rightStartX;
        final int commentLeft = rightStartX + sideMarginPx;
        final int commentRight = rightEndX - sideMarginPx;

        if (heroWidthPx < minHeroWidthDp * density
                || (commentRight - commentLeft) < MIN_READABLE_COMMENT_WIDTH_DP * density) {
            return null;
        }
        return new SplitGeometry(leftStartX, leftMeasureWidth, spineX,
                rightStartX, rightMeasureWidth, commentLeft, commentRight);
    }

    private static int computeLeftStartX(boolean isCardHero, float naturalHeroWidthDp,
                                         float minHeroWidthDp, int maxHeroAtZeroPx,
                                         int leftExtraRightPx, float density) {
        if (isCardHero || naturalHeroWidthDp <= 0f || leftExtraRightPx <= 0) {
            return 0;
        }
        final int naturalHeroPx = (int) Math.ceil(naturalHeroWidthDp * density);
        final int sparePx = maxHeroAtZeroPx - naturalHeroPx;
        final int maxStartForMinHero = Math.max(0,
                maxHeroAtZeroPx - (int) Math.ceil(minHeroWidthDp * density));
        return Math.max(0, Math.min(leftExtraRightPx, Math.min(sparePx, maxStartForMinHero)));
    }

    /**
     * @return The right-pane comment card width in dp matching {@link #computeSplitGeometry},
     *         or {@code 0f} if the feed width cannot accommodate a spacious split.
     */
    static float estimateCommentWidthDp(float feedWidthDp, float leftFraction, float spreadDp,
                                        float density, boolean isCardHero, float naturalHeroWidthDp) {
        if (density <= 0f) {
            return 0f;
        }
        SplitGeometry geom = computeSplitGeometry(
                Math.round(feedWidthDp * density),
                Math.round(MIN_PAGE_HEIGHT_DP * density),
                density, leftFraction, spreadDp, isCardHero, naturalHeroWidthDp);
        return geom != null ? (geom.commentRight() - geom.commentLeft()) / density : 0f;
    }

    /**
     * Vertically centers all {@link #SLOT_LEFT} items inside {@code [0, maxHeight]}, ignoring
     * collapsed {@code 0px} sections when inserting gaps.
     */
    static void placeLeftPane(byte[] roles, int[] heights, int[] outX, int[] outY,
                              int leftStartX, int maxHeight, int desiredGap) {
        final int sum = sumSlotHeights(roles, heights, SLOT_LEFT);
        final int nonZero = countNonZeroSlot(roles, heights, SLOT_LEFT);
        final int gaps = Math.max(0, nonZero - 1);
        final int extra = Math.max(0, maxHeight - sum);
        final int wanted = gaps * desiredGap;
        final int gap = wanted > extra ? (int) ((long) desiredGap * extra / wanted) : desiredGap;

        final int groupHeight = sum + gaps * gap;
        final int startY = Math.max(0, (maxHeight - groupHeight) / 2);
        placeSlotSequentially(roles, heights, outX, outY, SLOT_LEFT, leftStartX, startY, gap);
    }

    /**
     * Vertically centers the right-pane group (header/title/caption, reserved 0/1/2 comment band,
     * and footer action bar) inside {@code [0, maxHeight]}, skipping {@code 0px} items for gaps.
     */
    static RightPanePlacement placeRightPane(byte[] roles, int[] heights, int[] outX, int[] outY,
                                             int rightStartX, int maxHeight,
                                             int desiredGap, int noCommentGap,
                                             int oneCardPx, int minOneCardPx,
                                             int twoCardPx, int minTwoCardPx) {
        final int topSum = sumSlotHeights(roles, heights, SLOT_RIGHT_TOP);
        final int bottomSum = sumSlotHeights(roles, heights, SLOT_RIGHT_BOTTOM);
        final int topNonZero = countNonZeroSlot(roles, heights, SLOT_RIGHT_TOP);
        final int bottomNonZero = countNonZeroSlot(roles, heights, SLOT_RIGHT_BOTTOM);
        final int topGaps = Math.max(0, topNonZero - 1);
        final int bottomGaps = Math.max(0, bottomNonZero - 1);

        final int extra = Math.max(0, maxHeight - topSum - bottomSum);
        final int wantedInternal = (topGaps + bottomGaps) * desiredGap;
        final int gap = wantedInternal > extra
                ? (int) ((long) desiredGap * extra / wantedInternal)
                : desiredGap;

        final int topGroupHeight = topSum + topGaps * gap;
        final int bottomGroupHeight = bottomSum + bottomGaps * gap;
        final int freeBetween = Math.max(0, maxHeight - topGroupHeight - bottomGroupHeight);
        final int reservedComment = OneCardFeedPatch.BalancedArrangement.chooseCommentReservePx(
                freeBetween, oneCardPx, minOneCardPx, twoCardPx, minTwoCardPx);

        final int betweenGap;
        if (reservedComment > 0) {
            betweenGap = reservedComment;
        } else if (topNonZero > 0 && bottomNonZero > 0) {
            betweenGap = Math.min(noCommentGap, freeBetween);
        } else {
            betweenGap = 0;
        }

        final int totalGroupHeight = topGroupHeight + betweenGap + bottomGroupHeight;
        final int startY = Math.max(0, (maxHeight - totalGroupHeight) / 2);
        placeSlotSequentially(roles, heights, outX, outY, SLOT_RIGHT_TOP, rightStartX, startY, gap);

        final int commentBandTop = startY + topGroupHeight;
        final int commentBandBottom = commentBandTop + betweenGap;
        final int footerLocalTop = placeSlotSequentially(
                roles, heights, outX, outY, SLOT_RIGHT_BOTTOM, rightStartX, commentBandBottom, gap);
        return new RightPanePlacement(commentBandTop, commentBandBottom, footerLocalTop, reservedComment);
    }

    private static int sumSlotHeights(byte[] roles, int[] heights, byte slot) {
        int sum = 0;
        for (int i = 0; i < roles.length; i++) {
            if (roles[i] == slot && heights[i] > 0) {
                sum += heights[i];
            }
        }
        return sum;
    }

    private static int countNonZeroSlot(byte[] roles, int[] heights, byte slot) {
        int count = 0;
        for (int i = 0; i < roles.length; i++) {
            if (roles[i] == slot && heights[i] > 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * Places every item belonging to {@code slot} from {@code startY} downward.
     *
     * @return The Y position of the first non-zero item in {@code slot}, or {@code -1} if none.
     */
    private static int placeSlotSequentially(byte[] roles, int[] heights, int[] outX, int[] outY,
                                             byte slot, int x, int startY, int gap) {
        int y = startY;
        int firstVisibleY = -1;
        boolean placed = false;
        for (int i = 0; i < roles.length; i++) {
            if (roles[i] != slot) {
                continue;
            }
            outX[i] = x;
            if (heights[i] <= 0) {
                outY[i] = y;
                continue;
            }
            if (placed) {
                y += gap;
            } else {
                firstVisibleY = y;
            }
            outY[i] = y;
            y += heights[i];
            placed = true;
        }
        return firstVisibleY;
    }

    // endregion

    // region Compose MeasurePolicy implementation.

    /**
     * Custom Compose {@code MeasurePolicy} (interface added during patching) that arranges a
     * One Card post's section Boxes into two side-by-side pages, or delegates to the original
     * {@code ColumnMeasurePolicy} if the actual constraints cannot hold a spacious split.
     */
    public static final class BookSpreadMeasurePolicy {
        private final Object fallbackPolicy;
        @Nullable
        private final String fullId;
        private final byte[] roles;
        private final int weightedLeftIndex;
        private final float leftFraction;
        private final float spreadDp;
        private final float topPadDp;
        private final boolean isCardHero;
        private final float naturalHeroWidthDp;
        private final boolean compact;
        private final OneCardTopComment.CommentPlan commentPlan;

        BookSpreadMeasurePolicy(Object fallbackPolicy, @Nullable String fullId,
                                byte[] roles, int weightedLeftIndex,
                                float leftFraction, float spreadDp, float topPadDp,
                                boolean isCardHero, float naturalHeroWidthDp,
                                boolean compact, OneCardTopComment.CommentPlan commentPlan) {
            this.fallbackPolicy = fallbackPolicy;
            this.fullId = fullId;
            this.roles = roles;
            this.weightedLeftIndex = weightedLeftIndex;
            this.leftFraction = leftFraction;
            this.spreadDp = spreadDp;
            this.topPadDp = topPadDp;
            this.isCardHero = isCardHero;
            this.naturalHeroWidthDp = naturalHeroWidthDp;
            this.compact = compact;
            this.commentPlan = commentPlan;
        }

        /**
         * Called from the patched Compose {@code MeasurePolicy.measure} bridge method with
         * {@code maxWidth} and {@code maxHeight} already unpacked from {@code constraints}.
         */
        public Object measure(Object scope, List<?> measurables, long constraints,
                              int maxWidth, int maxHeight) {
            final int count = measurables.size();
            final float density = ComposeUtils.getDensity();
            final boolean bounded = maxWidth > 0 && maxWidth < Integer.MAX_VALUE
                    && maxHeight > 0 && maxHeight < Integer.MAX_VALUE;
            final SplitGeometry geom = bounded && count == roles.length
                    ? computeSplitGeometry(maxWidth, maxHeight, density, leftFraction, spreadDp,
                            isCardHero, naturalHeroWidthDp)
                    : null;

            if (geom == null || !(scope instanceof MeasureScopeAccess measureScope)) {
                clearSplitLayout(fullId);
                return ((MeasurePolicyAccess) fallbackPolicy).patch_measure(scope, measurables, constraints);
            }

            final PlaceableAccess[] placeables = new PlaceableAccess[count];
            final int[] heights = new int[count];
            final int[] xs = new int[count];
            final int[] ys = new int[count];
            final boolean[] startedMeasuring = new boolean[1];
            try {
                final int leftGap = Math.round((compact ? LEFT_COMPACT_GAP_DP : LEFT_HERO_GAP_DP) * density);
                final int rightGap = Math.round((compact ? RIGHT_COMPACT_GAP_DP : RIGHT_GROUP_GAP_DP) * density);
                final int noCommentGap = Math.round(RIGHT_NO_COMMENT_GAP_DP * density);

                measureLeftPane(measurables, placeables, heights, startedMeasuring,
                        geom.leftMeasureWidth(), maxHeight, leftGap);
                measureRightPane(measurables, placeables, heights, startedMeasuring,
                        geom.rightMeasureWidth(), maxHeight, rightGap);

                placeLeftPane(roles, heights, xs, ys, geom.leftStartX(), maxHeight, leftGap);
                RightPanePlacement right = placeRightPane(
                        roles, heights, xs, ys, geom.rightStartX(), maxHeight,
                        rightGap, noCommentGap,
                        Math.round(commentPlan.oneCardDp() * density),
                        Math.round(commentPlan.minOneCardDp() * density),
                        Math.round(commentPlan.twoCardDp() * density),
                        Math.round(commentPlan.minTwoCardDp() * density));

                final int spineInset = Math.min(maxHeight / 6, Math.round(SPINE_VERTICAL_INSET_DP * density));
                recordSplitLayout(fullId, new SplitLayout(
                        maxWidth, maxHeight, Math.round(topPadDp * density),
                        geom.spineX(), spineInset, Math.max(spineInset, maxHeight - spineInset),
                        geom.rightStartX(), geom.commentLeft(), geom.commentRight(),
                        right.commentBandTop(), right.commentBandBottom(),
                        right.footerLocalTop(), right.reservedCommentPx()));

                return measureScope.patch_layout(maxWidth, maxHeight, new PlacementCallback(placeables, xs, ys));
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardBookSpread measure failure", ex);
                clearSplitLayout(fullId);
                // Compose forbids measuring the same child twice in a single layout pass.
                if (!startedMeasuring[0]) {
                    return ((MeasurePolicyAccess) fallbackPolicy).patch_measure(scope, measurables, constraints);
                }
                return measureScope.patch_layout(maxWidth, maxHeight, new PlacementCallback(placeables, xs, ys));
            }
        }

        private void measureLeftPane(List<?> measurables, PlaceableAccess[] placeables,
                                     int[] heights, boolean[] startedMeasuring,
                                     int widthPx, int maxHeightPx, int gapPx) {
            int remaining = maxHeightPx;
            // Measure fixed-height siblings (e.g. title, flair) before the weighted body/link/media
            // so the weighted section smoothly absorbs the remaining vertical space.
            for (int i = 0; i < roles.length; i++) {
                if (roles[i] != SLOT_LEFT || i == weightedLeftIndex) {
                    continue;
                }
                final int h = measureChild(measurables.get(i), placeables, heights,
                        startedMeasuring, i, widthPx, remaining);
                if (h > 0) {
                    remaining = Math.max(0, remaining - h - gapPx);
                }
            }
            if (weightedLeftIndex >= 0 && weightedLeftIndex < roles.length
                    && roles[weightedLeftIndex] == SLOT_LEFT) {
                measureChild(measurables.get(weightedLeftIndex), placeables, heights,
                        startedMeasuring, weightedLeftIndex, widthPx, remaining);
            }
        }

        private void measureRightPane(List<?> measurables, PlaceableAccess[] placeables,
                                      int[] heights, boolean[] startedMeasuring,
                                      int widthPx, int maxHeightPx, int gapPx) {
            int remaining = maxHeightPx;
            // Measure the footer first so Like and Save are never squeezed out by a long title.
            for (int i = 0; i < roles.length; i++) {
                if (roles[i] != SLOT_RIGHT_BOTTOM) {
                    continue;
                }
                final int h = measureChild(measurables.get(i), placeables, heights,
                        startedMeasuring, i, widthPx, remaining);
                if (h > 0) {
                    remaining = Math.max(0, remaining - h - gapPx);
                }
            }
            for (int i = 0; i < roles.length; i++) {
                if (roles[i] != SLOT_RIGHT_TOP) {
                    continue;
                }
                final int h = measureChild(measurables.get(i), placeables, heights,
                        startedMeasuring, i, widthPx, remaining);
                if (h > 0) {
                    remaining = Math.max(0, remaining - h - gapPx);
                }
            }
        }

        private static int measureChild(Object rawMeasurable, PlaceableAccess[] placeables,
                                        int[] heights, boolean[] startedMeasuring,
                                        int index, int maxWidthPx, int maxHeightPx) {
            if (!(rawMeasurable instanceof MeasurableAccess measurable)) {
                return 0;
            }
            final int safeW = Math.max(0, maxWidthPx);
            final int safeH = Math.max(0, maxHeightPx);
            startedMeasuring[0] = true;
            PlaceableAccess placeable = measurable.patch_measure(0, safeW, 0, safeH);
            placeables[index] = placeable;
            final int height = placeable != null ? Math.max(0, placeable.patch_getHeight()) : 0;
            heights[index] = height;
            return height;
        }

        @Override
        public boolean equals(@Nullable Object other) {
            if (this == other) return true;
            if (!(other instanceof BookSpreadMeasurePolicy that)) return false;
            return weightedLeftIndex == that.weightedLeftIndex
                    && isCardHero == that.isCardHero
                    && compact == that.compact
                    && Float.compare(leftFraction, that.leftFraction) == 0
                    && Float.compare(spreadDp, that.spreadDp) == 0
                    && Float.compare(topPadDp, that.topPadDp) == 0
                    && Float.compare(naturalHeroWidthDp, that.naturalHeroWidthDp) == 0
                    && Objects.equals(fullId, that.fullId)
                    && Arrays.equals(roles, that.roles)
                    && commentPlan.equals(that.commentPlan)
                    && Objects.equals(fallbackPolicy, that.fallbackPolicy);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(fullId, weightedLeftIndex, leftFraction,
                    spreadDp, topPadDp, isCardHero, naturalHeroWidthDp,
                    compact, commentPlan, fallbackPolicy);
            return 31 * result + Arrays.hashCode(roles);
        }
    }

    /**
     * Explicit {@link Function1} class (never a lambda, so R8 keeps {@code invoke}).
     */
    private static final class PlacementCallback implements Function1<Object, Object> {
        private final PlaceableAccess[] placeables;
        private final int[] xs;
        private final int[] ys;

        PlacementCallback(PlaceableAccess[] placeables, int[] xs, int[] ys) {
            this.placeables = placeables;
            this.xs = xs;
            this.ys = ys;
        }

        @Override
        public Object invoke(Object scope) {
            if (scope instanceof PlacementScopeAccess placement) {
                for (int i = 0; i < placeables.length; i++) {
                    PlaceableAccess placeable = placeables[i];
                    if (placeable != null) {
                        placement.patch_place(placeable, xs[i], ys[i]);
                    }
                }
            }
            return null;
        }
    }

    // endregion
}
