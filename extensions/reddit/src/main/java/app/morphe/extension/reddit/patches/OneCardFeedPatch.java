/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import static app.morphe.extension.reddit.utils.ComposeUtils.unpackFirst;
import static app.morphe.extension.reddit.utils.ComposeUtils.unpackSecond;

import android.app.Activity;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;

import androidx.annotation.ColorInt;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.reddit.patches.FeedHookPatch.FeedContext;
import app.morphe.extension.reddit.patches.FeedHookPatch.VisibilityFlow;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.CardModifier;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.LayoutCoordinates;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.WindowLayoutCoordinates;
import app.morphe.extension.reddit.patches.VolumeKeyNavigationPatch.FeedEntry;
import app.morphe.extension.reddit.patches.VolumeKeyNavigationPatch.LazyListItem;
import app.morphe.extension.reddit.patches.VolumeKeyNavigationPatch.LazyListState;
import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.reddit.utils.ComposeUtils;
import app.morphe.extension.reddit.utils.ComposeUtils.Modifier;
import app.morphe.extension.reddit.utils.ComposeUtils.MutableState;
import app.morphe.extension.shared.Logger;
import kotlin.jvm.functions.Function1;

/**
 * Shows one complete feed post per screen in the "Minimal" layout:
 * pure black background, bare header at the top, uncropped media framed with 20dp rounded corners,
 * a tight single-color glow and 1dp glass rim, title and short caption below the media, bare
 * left-aligned action buttons, and a floating Prev / dots / Next dock above the navigation bar.
 * <p>
 * Note: {@link Function1} callbacks must be explicit classes and must never be instantiated in
 * {@code <clinit>}, because settings can load this class on older Reddit versions.
 */
@SuppressWarnings("unused")
public final class OneCardFeedPatch {

    // region Patch interfaces added to Reddit classes during patching.

    public interface OneCardModifier {
        Object patch_height(float dp);

        Object patch_fillMaxWidth();

        Object patch_wrapContentCenter();

        Object patch_aspectRatio(float ratio);
    }

    public interface LazyListInfo {
        int patch_getViewportEnd();

        int patch_getTotalItemsCount();
    }

    public interface PostSectionAccess {
        String patch_getOneCardLinkId();

        Object patch_getOneCardSections();

        void patch_setOneCardSections(Object[] sections);
    }

    public interface MediaSize {
        int patch_getWidth();

        int patch_getHeight();
    }

    public interface MediaSource {
        @Nullable
        Object patch_getSize();
    }

    public interface MediaSection {
    }

    public interface ImageElement {
        @Nullable
        Object patch_getPreview();

        @Nullable
        Object patch_getTranslatedPreview();

        boolean patch_isShowTranslation();
    }

    public interface ImageSection extends MediaSection {
        @Nullable
        Object patch_getImageData();
    }

    public interface VideoElement {
        @Nullable
        Object patch_getPreview();

        int patch_getWidth();

        int patch_getHeight();
    }

    public interface VideoSection extends MediaSection {
        @Nullable
        Object patch_getVideoData();
    }

    public interface GalleryPage {
        @Nullable
        Object patch_getMediaSource();
    }

    public interface GalleryElement {
        @Nullable
        List<?> patch_getPages();

        int patch_getSelectedPosition();
    }

    public interface GallerySection extends MediaSection {
        @Nullable
        Object patch_getGalleryData();
    }

    public interface YouTubeSection extends MediaSection {
        int patch_getWidth();

        int patch_getHeight();
    }

    public interface MediaLinkElement {
        @Nullable
        Object patch_getPreview();
    }

    public interface MediaLinkSection extends MediaSection {
        @Nullable
        Object patch_getMediaLinkData();
    }

    public interface HeaderSection {
    }

    public interface TitleSection {
    }

    public interface FlairSection {
    }

    public interface BodyTextSection {
    }

    public interface FooterSection {
    }

    public interface AwardsSection extends FooterSection {
    }

    /**
     * Rich non-media sections (link preview card, crosspost, poll, gallery with footer) that
     * shrink to fit inside the page without forcing a single image aspect ratio.
     */
    public interface FlexSection {
    }

    public interface LinkCardSection extends FlexSection {
    }

    /**
     * Added to Reddit's QSF tracking wrapper section so wrapped headers, links, media, and footers
     * are classified by their real inner section type.
     */
    public interface SectionWrapper {
        @Nullable
        Object patch_getWrappedSection();
    }

    /**
     * Added to ActionBarVoteState so One Card feed vote groups can be recognized across
     * independent recompositions without affecting post detail, comments, or the media viewer.
     */
    public interface VoteStateAccess {
        @Nullable
        Object patch_getOnVoteClick();
    }

    /**
     * Added to Compose's TextStyle so One Card can boost post title and body/caption typography
     * cleanly on unfolded tablet-sized screens without touching folded cover screens.
     */
    public interface TextStyleAccess {
        long patch_getFontSize();

        long patch_getLineHeight();

        Object patch_withTextSize(long fontSize, long lineHeight, int mask);
    }

    // endregion

    // region Layout constants (matching the Minimal preset).

    static final float HERO_CORNER_DP = 20f;
    static final float SIDE_MARGIN_DP = 16f;
    static final float DOCK_HEIGHT_DP = 38f;
    static final float DOCK_HEIGHT_COMPACT_DP = 34f;
    static final float COMPACT_WINDOW_HEIGHT_DP = 480f;
    static final int CAPTION_MAX_LINES = 2;
    static final int MAX_CAPTION_LINES = 6;
    private static final float LARGE_FEED_WIDTH_DP = 560f;
    private static final float UNFOLDED_TEXT_SCALE = 1.16f;
    private static final float MAX_EFFECTIVE_FONT_SCALE = 1.45f;
    private static final long TEXT_UNIT_TYPE_MASK = 0xFF00000000L;
    private static final int TEXT_STYLE_MASK_FONT_ONLY = 0xFFFFFD;
    private static final int TEXT_STYLE_MASK_FONT_AND_LINE_HEIGHT = 0xFDFFFD;
    private static final float TALL_CAPTION_PAGE_HEIGHT_DP = 520f;
    private static final float TALL_STACKED_CAPTION_PAGE_HEIGHT_DP = 540f;
    private static final float TALL_TEXT_PAGE_HEIGHT_DP = 560f;
    private static final float EXTRA_TALL_TEXT_PAGE_HEIGHT_DP = 700f;

    private static final float MIN_PAGE_HEIGHT_DP = 160f;
    private static final float COMPACT_PAGE_HEIGHT_DP = 360f;
    private static final float TIGHT_PAGE_HEIGHT_DP = 260f;
    private static final float FALLBACK_TOP_BAR_DP = 56f;
    private static final float HIDDEN_NAV_CLEARANCE_DP = 2f;
    private static final float BOTTOM_RESERVE_CUSHION_DP = 4f;
    private static final float MIN_FEED_HEIGHT_FRACTION = 0.4f;
    private static final float METRIC_CHANGE_EPSILON_DP = 1f;

    private static final float MIN_ASPECT_RATIO = 0.2f;
    private static final float MAX_ASPECT_RATIO = 5f;

    private static final float MAX_GLOW_SPREAD_PAGE_FRACTION = 0.14f;
    private static final float MAX_GLOW_SPREAD_COMPACT_DP = 24f;
    private static final float MAX_GLOW_SPREAD_TIGHT_DP = 12f;

    private static final float COLUMN_TOP_PAD_DP = 10f;
    private static final float COLUMN_BOTTOM_PAD_DP = 8f;
    private static final float COLUMN_COMPACT_PAD_DP = 2f;
    private static final float GLOW_TOP_GAP_DP = 6f;
    private static final float GLOW_BOTTOM_GAP_DP = 8f;
    private static final float GLOW_COMPACT_TOP_GAP_DP = 6f;
    private static final float GLOW_COMPACT_BOTTOM_GAP_DP = 8f;
    private static final float GLOW_TIGHT_GAP_DP = 4f;
    private static final float FLEX_VERTICAL_PAD_DP = 10f;
    private static final float FLEX_COMPACT_VERTICAL_PAD_DP = 4f;
    private static final float CARD_HERO_INNER_VERTICAL_PAD_DP = 16f;
    private static final float LINK_CARD_INNER_VERTICAL_PAD_DP = 14f;
    private static final float CARD_HERO_COMPACT_VERTICAL_PAD_DP = 8f;
    private static final float BOTTOM_GROUP_GAP_DP = 8f;
    private static final float HERO_GROUP_GAP_DP = 6f;
    private static final float MAX_STACKED_EDGE_GAP_DP = 16f;
    private static final float MAX_STACKED_COMPACT_EDGE_GAP_DP = 8f;
    private static final float MAX_COMMENT_FOOTER_CUSHION_DP = 4f;
    private static final float MIN_STACKED_MEDIA_CHROME_DP = 80f;
    private static final float COMMENT_FETCH_BUFFER_DP = 10f;
    private static final byte[] EMPTY_SPLIT_ROLES = new byte[0];

    private static final float NAV_SCROLL_THRESHOLD_DP = 18f;
    private static final long NAV_SCROLL_RESET_MS = 300L;
    private static final long NAV_SCROLL_SUPPRESS_MS = 450L;
    private static final long RAPID_STEP_WINDOW_MS = 180L;
    private static final long POST_STEP_REFRESH_MS = 100L;
    private static final long DOCK_REFRESH_DEBOUNCE_MS = 40L;
    private static final long REALIGN_DELAY_MS = 150L;
    private static final float TOP_BAR_HIDDEN_TOLERANCE_DP = 4f;
    private static final float TOP_BAR_SHOWN_THRESHOLD_DP = 12f;
    private static final float TOP_BAR_REALIGN_TOLERANCE_DP = 4f;
    private static final float TOP_BAR_REALIGN_EXTRA_SLACK_DP = 16f;
    private static final long TOP_BAR_REALIGN_DELAY_MS = 380L;
    private static final long TOP_BAR_REALIGN_QUIET_MS = 220L;
    private static final int TOP_BAR_REALIGN_MAX_RETRIES = 6;
    private static final int MAX_ELIGIBLE_POSTS = 300;

    private static final Set<String> HOME_PAGER_FEED_TYPES = Set.of(
            "HOME", "POPULAR", "LATEST", "NEWS", "FOLLOWING", "ALL"
    );

    private static final Set<String> ONE_CARD_FEED_TYPES = Set.of(
            "HOME", "POPULAR", "LATEST", "NEWS", "FOLLOWING", "ALL", "CUSTOM", "SUBREDDIT"
    );

    private static final Set<String> PILL_APPEARANCES = Set.of(
            "Bordered", "BorderedWeak", "Secondary"
    );

    // endregion

    // region State.

    private static final boolean ENABLED = Settings.ONE_CARD_FEED.get();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final Map<VisibilityFlow, String> feedTypesByFlow =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> feedTypesByListState =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> oneCardListStates =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, PostLayoutInfo> postLayouts = new WeakHashMap<>();
    private static final Map<Object, Boolean> textSectionHasMedia = new WeakHashMap<>();
    private static final Map<Object, Boolean> textSectionIsSplit = new WeakHashMap<>();
    private static final Map<Object, Boolean> oneCardVoteClicks = new WeakHashMap<>();
    private static final Set<String> topCommentEligiblePosts = Collections.newSetFromMap(
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_ELIGIBLE_POSTS;
                }
            });

    @Nullable
    private static Object heroShape;
    @Nullable
    private static Object rectShape;
    @Nullable
    private static MutableState layoutTickState;
    private static int layoutTick;
    private static boolean layoutBumpPosted;
    private static float lastConfiguredSpreadDp = -1f;
    private static boolean lastBookSpreadEnabled = Settings.ONE_CARD_BOOK_SPREAD.get();

    // Bottom navigation bar auto-hide state (main thread).
    private static boolean navBarHidden;
    private static float scrollDeltaAccumPx;
    private static long lastScrollDeltaAtMs;
    private static long lastCardScrollAtMs;
    private static long suppressScrollDeltaUntilMs;

    // Observed Home-pager top app bar collapse state (main thread).
    private static WeakReference<LayoutCoordinates> homeTopBarCoordsRef = new WeakReference<>(null);
    private static float lastHomeTopBarBottomPx = Float.NaN;
    private static boolean homeTopBarHidden;
    private static int topBarRealignRetries;

    // Active feed action bar scope (main thread, strictly around PostFooterFingerprint's call).
    private static boolean composingOneCardActionBar;

    // Currently focused post key for on-demand top-comment fetching (main thread).
    @Nullable
    private static String focusedPostKey;

    // Window & feed geometry in pixels (main thread).
    private static int windowWidthPx;
    private static int windowHeightPx;
    private static int systemTopPx;
    private static int systemBottomPx;
    private static int dockTopInWindowPx;
    private static float feedLeftInWindowPx;
    private static float feedTopInWindowPx;
    private static int feedWidthPx;
    private static int feedHeightPx;
    private static float lastEdgeToEdgeOffsetTopDp = -1f;
    private static boolean pendingRealignAfterBounds;
    private static PageMetrics cachedMetrics =
            new PageMetrics(560f, 120f, 400f, 560f, false, false, false);

    // Per-post-unit handshake with RoundedPostCardsPatch (strictly consecutive on main thread).
    private static boolean pendingOneCardPost;
    @Nullable
    private static String pendingPostKey;

    // Two-instruction handshake for title and preview-text maxLines hooks (main thread).
    @Nullable
    private static Object selectedTextSection;
    @Nullable
    private static Object selectedTextContext;

    // Last-used post layout fast path (main thread).
    @Nullable
    private static Object lastPostRef;
    @Nullable
    private static PostLayoutInfo lastPostInfo;

    // Active scroll index tracking for rapid Prev/Next taps and rotate/fold realignment.
    private static WeakReference<LazyListState> lastSteppedStateRef = new WeakReference<>(null);
    private static int lastSteppedIndex = -1;
    private static long lastSteppedAtMs;
    private static int lastKnownIndex;

    private static boolean dockRefreshPosted;

    private static final Runnable BUMP_LAYOUT_TICK = OneCardFeedPatch::runBumpLayoutTick;
    private static final Runnable REFRESH_DOCK = OneCardFeedPatch::runRefreshDock;
    private static final Runnable REALIGN_POST = OneCardFeedPatch::runRealignPost;
    private static final Runnable REALIGN_IF_MISALIGNED = OneCardFeedPatch::runRealignIfMisaligned;

    // endregion

    private OneCardFeedPatch() {
    }

    /**
     * @return If this patch was applied during patching.
     */
    @SuppressWarnings("SameReturnValue")
    public static boolean isPatchIncluded() {
        return false; // Modified during patching.
    }

    /**
     * @return If One card feed is enabled and its patch hooks are active.
     */
    public static boolean isEnabled() {
        return ENABLED && isPatchIncluded();
    }

    static boolean isBookSpreadEnabled() {
        return Settings.ONE_CARD_BOOK_SPREAD.get();
    }

    static boolean isTrackingFeeds() {
        return isEnabled();
    }

    static boolean isPostDetailShown() {
        return OneCardFeedDock.isPostDetailPagerShown();
    }

    /**
     * @return If Reddit's own feed media side padding and inner rounded outline should be stripped
     *         so the One Card media Box owns the exact 16dp margin, 20dp clip, and 1dp glass rim.
     */
    static boolean shouldStripFeedMediaChrome() {
        return isEnabled() && !isPostDetailShown();
    }

    static boolean isOneCardFeedType(@Nullable Enum<?> feedType) {
        return feedType != null && ONE_CARD_FEED_TYPES.contains(feedType.name());
    }

    static boolean isOneCardListState(@Nullable Object state) {
        return isEnabled() && state != null && oneCardListStates.containsKey(state);
    }

    static boolean hasActiveOneCardFeed() {
        if (!isEnabled()) {
            return false;
        }
        VisibilityFlow flow = FeedHookPatch.findOnScreenFeed();
        if (flow == null) {
            return false;
        }
        String typeName = feedTypesByFlow.get(flow);
        return typeName != null && ONE_CARD_FEED_TYPES.contains(typeName);
    }

    static float getDockHeightDp(float windowHeightDp) {
        return windowHeightDp > 0f && windowHeightDp < COMPACT_WINDOW_HEIGHT_DP
                ? DOCK_HEIGHT_COMPACT_DP
                : DOCK_HEIGHT_DP;
    }

    /**
     * @return The ambient glow spread (in dp) used by both glow drawing and vertical text clearance,
     *         capped on short screens so the photo always keeps plenty of room.
     */
    static float getEffectiveGlowSpreadDp() {
        return computeEffectiveGlowSpreadDp(AmbientCardLight.getConfiguredSpreadDp(), cachedMetrics);
    }

    static float computeEffectiveGlowSpreadDp(float configuredDp, PageMetrics metrics) {
        return computeEffectiveGlowSpreadDp(
                configuredDp, metrics.pageHeightDp, metrics.compact, metrics.tight,
                metrics.bookSpreadWindow && isBookSpreadEnabled());
    }

    static float computeEffectiveGlowSpreadDp(float configuredDp, float pageHeightDp,
                                              boolean compact, boolean tight,
                                              boolean capForBookSpread) {
        if (configuredDp <= 0f) {
            return 0f;
        }
        float maxSpread;
        if (tight) {
            maxSpread = MAX_GLOW_SPREAD_TIGHT_DP;
        } else if (compact) {
            maxSpread = MAX_GLOW_SPREAD_COMPACT_DP;
        } else {
            maxSpread = Math.max(MAX_GLOW_SPREAD_COMPACT_DP,
                    pageHeightDp * MAX_GLOW_SPREAD_PAGE_FRACTION);
            if (capForBookSpread) {
                maxSpread = Math.min(maxSpread, OneCardBookSpread.MAX_GLOW_SPREAD_DP);
            }
        }
        return Math.min(configuredDp, maxSpread);
    }

    // region Bottom navigation bar auto-hide.

    static boolean isControllingNavBar() {
        return isEnabled()
                && !GlassNavigationBarPatch.isSideRailLayout()
                && !isPostDetailShown()
                && !OneCardFeedDock.isSearchScreenShown()
                && hasActiveOneCardFeed();
    }

    static boolean isNavBarHidden() {
        return navBarHidden;
    }

    static float getEffectiveNavClearanceDp() {
        if (navBarHidden && !GlassNavigationBarPatch.isSideRailLayout()) {
            return HIDDEN_NAV_CLEARANCE_DP;
        }
        return GlassNavigationBarPatch.getBottomBarClearanceDp();
    }

    static void setNavBarHidden(boolean hidden) {
        if (!isEnabled()) {
            return;
        }
        if (hidden && GlassNavigationBarPatch.isSideRailLayout()) {
            return;
        }
        if (navBarHidden == hidden) {
            return;
        }
        navBarHidden = hidden;
        scrollDeltaAccumPx = 0f;
        DisableBottomBarAutoHidePatch.setNavBarShown(!hidden);
        OneCardFeedDock.onNavBarVisibilityChanged();
        recomputePageMetrics(true);
    }

    static void onSnapFlick(boolean forward) {
        suppressScrollDeltaUntilMs = SystemClock.uptimeMillis() + NAV_SCROLL_SUPPRESS_MS;
        scrollDeltaAccumPx = 0f;
        setNavBarHidden(forward);
        scheduleTopBarRealign();
    }

    static void onSnapSlowRelease(boolean snappedToNext, boolean atFirstPost) {
        // Ignore the spring snap-back motion so a gentle drag-up doesn't immediately re-hide the bar.
        suppressScrollDeltaUntilMs = SystemClock.uptimeMillis() + NAV_SCROLL_SUPPRESS_MS;
        scrollDeltaAccumPx = 0f;
        if (snappedToNext) {
            setNavBarHidden(true);
        } else if (atFirstPost) {
            setNavBarHidden(false);
        }
        scheduleTopBarRealign();
    }

    /**
     * Tracks manual vertical dragging on the focused card so the bottom bar starts hiding on scroll
     * down and reappears on scroll up before the finger is lifted.
     *
     * @param deltaYPx Change in the card's Y offset (negative = scrolling down to the next post).
     */
    static void onCardScrolled(float deltaYPx) {
        if (!isEnabled() || deltaYPx == 0f) {
            return;
        }
        final long now = SystemClock.uptimeMillis();
        // Record every scroll movement (including spring snaps and side-rail mode) so top-bar
        // realignment waits until the feed has actually settled.
        lastCardScrollAtMs = now;
        if (!isControllingNavBar() || now < suppressScrollDeltaUntilMs) {
            return;
        }
        final boolean directionFlipped = scrollDeltaAccumPx != 0f
                && (scrollDeltaAccumPx > 0f) != (deltaYPx > 0f);
        if (directionFlipped || now - lastScrollDeltaAtMs > NAV_SCROLL_RESET_MS) {
            scrollDeltaAccumPx = 0f;
        }
        lastScrollDeltaAtMs = now;
        scrollDeltaAccumPx += deltaYPx;

        final float thresholdPx = NAV_SCROLL_THRESHOLD_DP * getSafeDensity();
        if (scrollDeltaAccumPx <= -thresholdPx) {
            scrollDeltaAccumPx = 0f;
            if (!navBarHidden) {
                MAIN_HANDLER.post(() -> setNavBarHidden(true));
            }
        } else if (scrollDeltaAccumPx >= thresholdPx) {
            scrollDeltaAccumPx = 0f;
            if (navBarHidden) {
                MAIN_HANDLER.post(() -> setNavBarHidden(false));
            }
        }
    }

    // endregion

    // region Feed tracking and lifecycle.

    static void onListFeed(@Nullable FeedContext feedContext,
                           @Nullable Object listState,
                           @Nullable Enum<?> feedType) {
        if (!isEnabled()) {
            return;
        }
        if (feedContext != null) {
            VisibilityFlow flow = feedContext.patch_getFeedVisibilityFlow();
            if (flow != null) {
                if (feedType != null) {
                    feedTypesByFlow.put(flow, feedType.name());
                } else {
                    feedTypesByFlow.remove(flow);
                }
            }
        }
        if (listState != null) {
            if (feedType != null) {
                feedTypesByListState.put(listState, feedType.name());
            } else {
                feedTypesByListState.remove(listState);
            }
            if (isOneCardFeedType(feedType)) {
                oneCardListStates.put(listState, Boolean.TRUE);
            } else {
                oneCardListStates.remove(listState);
            }
        }
    }

    static void onFeedsChanged() {
        if (!isEnabled()) {
            return;
        }
        if (!hasActiveOneCardFeed()) {
            // Never leave the user without a navigation bar on non-feed tabs.
            setNavBarHidden(false);
        }
        recomputePageMetrics(true);
        OneCardFeedDock.updateVisibility();
        scheduleDockRefresh();
    }

    static void onFeedListStateChanged() {
        if (!isEnabled()) {
            return;
        }
        recomputePageMetrics(true);
        scheduleDockRefresh();
    }

    static void onCardPositioned() {
        if (!isEnabled()) {
            return;
        }
        scheduleDockRefresh();
    }

    static void onCardFocused(@Nullable String postKey) {
        if (!isEnabled()) {
            return;
        }
        focusedPostKey = OneCardTopComment.normalizeFullId(postKey);
        if (canWindowShowComments(getPageMetrics())) {
            requestFocusedTopCommentIfEligible();
        }
    }

    private static boolean canWindowShowComments(PageMetrics metrics) {
        return !metrics.compact || (metrics.bookSpreadWindow && isBookSpreadEnabled());
    }

    private static void requestFocusedTopCommentIfEligible() {
        String fullId = focusedPostKey;
        if (fullId != null && topCommentEligiblePosts.contains(fullId)) {
            OneCardTopComment.requestIfNeeded(fullId);
        }
    }

    static boolean isTopCommentEligiblePost(@Nullable String postKey) {
        String fullId = OneCardTopComment.normalizeFullId(postKey);
        return fullId != null && topCommentEligiblePosts.contains(fullId);
    }

    static void onTopCommentLoaded(String fullId) {
        if (!isEnabled()) {
            return;
        }
        postLayoutBump();
        AmbientCardLight.requestRedraw();
    }

    static void onAccentColorChanged(@ColorInt int argb) {
        if (!isEnabled()) {
            return;
        }
        OneCardFeedDock.setAccentColor(argb);
    }

    static Object attachFeedBounds(Object modifier) {
        return ((CardModifier) modifier).patch_onGloballyPositioned(FeedBoundsCallback.INSTANCE);
    }

    /**
     * Attaches a bounds listener to the Home-pager top app bar (via
     * {@link SeeThroughStatusBarPatch#getAppBarModifier}) so One Card can reclaim its height while
     * it is collapsed, without ever assuming it is hidden.
     */
    static Object attachHomeTopBarBounds(Object modifier) {
        if (!isEnabled() || !(modifier instanceof CardModifier cardModifier)) {
            return modifier;
        }
        try {
            return cardModifier.patch_onGloballyPositioned(HomeTopBarBoundsCallback.INSTANCE);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch attachHomeTopBarBounds failure", ex);
            return modifier;
        }
    }

    static boolean canCollapseTopBarForFeed(@Nullable Object listState) {
        return canCollapseTopBarForFeed(listState, getCurrentFeedTopPx(), getSafeDensity());
    }

    private static boolean canCollapseTopBarForFeed(@Nullable Object listState,
                                                    float feedTopPx, float density) {
        if (!isEnabled() || listState == null) {
            return false;
        }
        String feedType = feedTypesByListState.get(listState);
        return feedType != null
                && HOME_PAGER_FEED_TYPES.contains(feedType)
                && isHomeTopBarAttached()
                && isFeedEdgeToEdge(feedTopPx, density);
    }

    static boolean isHomeTopBarHiddenForFeed(@Nullable Object listState) {
        return homeTopBarHidden && canCollapseTopBarForFeed(listState);
    }

    static float getHiddenTopOffsetPx(float feedTopPx) {
        return Math.max(0f, systemTopPx - feedTopPx);
    }

    static int getHiddenTopOffsetPx() {
        if (feedHeightPx > 0) {
            return Math.round(getHiddenTopOffsetPx(feedTopInWindowPx));
        }
        return Math.max(0, SeeThroughStatusBarPatch.getFeedTopInset());
    }

    private static float getCurrentFeedTopPx() {
        return feedHeightPx > 0 ? feedTopInWindowPx : 0f;
    }

    private static boolean isFeedEdgeToEdge(float feedTopPx, float density) {
        return feedTopPx <= systemTopPx + TOP_BAR_HIDDEN_TOLERANCE_DP * density;
    }

    private static boolean isHomeTopBarAttached() {
        LayoutCoordinates coords = homeTopBarCoordsRef.get();
        return coords != null && coords.patch_isAttached();
    }

    static boolean computeNextTopBarHidden(boolean currentHidden, float bottomPx,
                                           int statusTopPx, float density) {
        // Hysteresis prevents mid-animation frames from thrashing layout back and forth.
        if (bottomPx <= statusTopPx + TOP_BAR_HIDDEN_TOLERANCE_DP * density) {
            return true;
        }
        if (bottomPx >= statusTopPx + TOP_BAR_SHOWN_THRESHOLD_DP * density) {
            return false;
        }
        return currentHidden;
    }

    private static void onHomeTopBarBoundsChanged(LayoutCoordinates coordinates,
                                                  float leftPx, float topPx,
                                                  int widthPx, int heightPx) {
        if (widthPx <= 0 || heightPx <= 0) {
            return;
        }
        final int winW = windowWidthPx > 0
                ? windowWidthPx
                : Resources.getSystem().getDisplayMetrics().widthPixels;
        if (leftPx >= winW || leftPx + widthPx <= 0f) {
            return;
        }
        final boolean wasTracked = isHomeTopBarAttached();
        homeTopBarCoordsRef = new WeakReference<>(coordinates);
        final float bottomPx = topPx + heightPx;
        lastHomeTopBarBottomPx = bottomPx;
        if (windowHeightPx <= 0) {
            return;
        }
        final boolean nextHidden = computeNextTopBarHidden(
                homeTopBarHidden, bottomPx, systemTopPx, getSafeDensity());
        if (nextHidden != homeTopBarHidden) {
            homeTopBarHidden = nextHidden;
            // recomputePageMetrics posts the Compose layout bump asynchronously (safe in placement).
            recomputePageMetrics(true);
            scheduleTopBarRealign();
        } else if (!wasTracked) {
            recomputePageMetrics(true);
        }
    }

    /**
     * Injection point.
     */
    public static void onMainActivityResumed(Activity activity) {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onMainActivityResumed(activity);
            final float configuredSpread = AmbientCardLight.getConfiguredSpreadDp();
            final boolean bookSpread = isBookSpreadEnabled();
            final boolean spreadChanged = lastConfiguredSpreadDp >= 0f && configuredSpread != lastConfiguredSpreadDp;
            if (spreadChanged || bookSpread != lastBookSpreadEnabled) {
                postLayoutBump();
                AmbientCardLight.requestRedraw();
            }
            lastConfiguredSpreadDp = configuredSpread;
            lastBookSpreadEnabled = bookSpread;
            recomputePageMetrics(true);
            scheduleDockRefresh();
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch onMainActivityResumed failure", ex);
        }
    }

    /**
     * Injection point.
     */
    public static void onMainActivityPaused() {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onMainActivityPaused();
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch onMainActivityPaused failure", ex);
        }
    }

    /**
     * Injection point.
     */
    public static void onPostDetailPagerViewCreated(View view) {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onPostDetailPagerViewCreated(view);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch onPostDetailPagerViewCreated failure", ex);
        }
    }

    /**
     * Injection point.
     */
    public static void onScreenAttached(Object screen) {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onScreenAttachChanged(screen, true);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch onScreenAttached failure", ex);
        }
    }

    /**
     * Injection point.
     */
    public static void onScreenDetached(Object screen) {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onScreenAttachChanged(screen, false);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch onScreenDetached failure", ex);
        }
    }

    // endregion

    // region Page-height and window geometry.

    static final class PageMetrics {
        final float pageHeightDp;
        final float bottomReserveDp;
        final float feedWidthDp;
        final float stablePageHeightDp;
        final boolean compact;
        final boolean tight;
        final boolean bookSpreadWindow;

        PageMetrics(float pageHeightDp, float bottomReserveDp,
                    float feedWidthDp, float stablePageHeightDp,
                    boolean compact, boolean tight, boolean bookSpreadWindow) {
            this.pageHeightDp = pageHeightDp;
            this.bottomReserveDp = bottomReserveDp;
            this.feedWidthDp = feedWidthDp;
            this.stablePageHeightDp = stablePageHeightDp;
            this.compact = compact;
            this.tight = tight;
            this.bookSpreadWindow = bookSpreadWindow;
        }
    }

    static void onWindowMetricsChanged(int winWidthPx, int winHeightPx,
                                       int sysTopPx, int sysBottomPx,
                                       int dockTopPx, boolean sizeChanged) {
        final boolean topInsetChanged = windowHeightPx <= 0 || systemTopPx != sysTopPx;
        windowWidthPx = winWidthPx;
        windowHeightPx = winHeightPx;
        systemTopPx = sysTopPx;
        systemBottomPx = sysBottomPx;
        dockTopInWindowPx = dockTopPx;
        if (sizeChanged) {
            // Reset stale feed bounds until the rotated/folded LazyColumn reports its new size.
            feedWidthPx = 0;
            feedHeightPx = 0;
            lastHomeTopBarBottomPx = Float.NaN;
            pendingRealignAfterBounds = true;
        } else if (topInsetChanged && isHomeTopBarAttached() && !Float.isNaN(lastHomeTopBarBottomPx)) {
            homeTopBarHidden = computeNextTopBarHidden(
                    homeTopBarHidden, lastHomeTopBarBottomPx, systemTopPx, getSafeDensity());
        }
        recomputePageMetrics(true);
        if (sizeChanged) {
            scheduleRealign();
        }
    }

    private static void onFeedBoundsChanged(float leftPx, float topPx, int widthPx, int heightPx) {
        if (widthPx <= 0 || heightPx <= 0) {
            return;
        }
        final int winW = windowWidthPx > 0 ? windowWidthPx : Resources.getSystem().getDisplayMetrics().widthPixels;
        final int winH = windowHeightPx > 0 ? windowHeightPx : Resources.getSystem().getDisplayMetrics().heightPixels;
        // Ignore off-screen sibling tabs in the home pager and tiny nested lists.
        if (leftPx >= winW || leftPx + widthPx <= 0f || heightPx < winH * MIN_FEED_HEIGHT_FRACTION) {
            return;
        }
        final boolean horizontalChanged = Math.abs(leftPx - feedLeftInWindowPx) >= 2f
                || Math.abs(widthPx - feedWidthPx) >= 2;
        final boolean verticalChanged = Math.abs(topPx - feedTopInWindowPx) >= 2f
                || Math.abs(heightPx - feedHeightPx) >= 2;
        if (!horizontalChanged && !verticalChanged) {
            return;
        }

        feedLeftInWindowPx = leftPx;
        feedTopInWindowPx = topPx;
        feedWidthPx = widthPx;
        feedHeightPx = heightPx;
        if (horizontalChanged) {
            OneCardFeedDock.onFeedHorizontalBoundsChanged(Math.round(leftPx), widthPx);
        }
        recomputePageMetrics(true);
        if (pendingRealignAfterBounds) {
            pendingRealignAfterBounds = false;
            scheduleRealign();
        }
    }

    private static PageMetrics getPageMetrics() {
        recomputePageMetrics(false);
        return cachedMetrics;
    }

    private static void recomputePageMetrics(boolean notifyIfChanged) {
        final float density = getSafeDensity();
        final int winW = windowWidthPx > 0
                ? windowWidthPx
                : Resources.getSystem().getDisplayMetrics().widthPixels;
        final int winH = windowHeightPx > 0
                ? windowHeightPx
                : Resources.getSystem().getDisplayMetrics().heightPixels;
        if (winW <= 0 || winH <= 0) {
            return;
        }

        final float feedW = feedWidthPx > 0 ? feedWidthPx : winW;
        final float feedTop = getCurrentFeedTopPx();
        final float feedHeight = feedHeightPx > 0 ? feedHeightPx : winH;
        final ActiveFeed active = findActiveFeed();
        final float shownTopOffsetPx = resolveShownTopOffsetPx(feedTop, density, active);
        final float hiddenTopOffsetPx = Math.min(shownTopOffsetPx, getHiddenTopOffsetPx(feedTop));
        final boolean canCollapse = active != null
                && canCollapseTopBarForFeed(active.state, feedTop, density);
        final float topOffsetPx = (canCollapse && homeTopBarHidden)
                ? hiddenTopOffsetPx
                : shownTopOffsetPx;
        final float stableTopOffsetPx = canCollapse ? hiddenTopOffsetPx : shownTopOffsetPx;

        final float dockDp = getDockHeightDp(winH / density);
        final float hiddenDockTop = winH - systemBottomPx - (HIDDEN_NAV_CLEARANCE_DP + dockDp) * density;
        final float dockTop;
        if (dockTopInWindowPx > 0) {
            dockTop = dockTopInWindowPx;
        } else {
            final float navDp = getEffectiveNavClearanceDp();
            dockTop = winH - systemBottomPx - (navDp + dockDp) * density;
        }

        PageMetrics next = computePageMetrics(
                feedTop, feedHeight, topOffsetPx, stableTopOffsetPx,
                dockTop, hiddenDockTop, winW, winH, feedW, density);
        final boolean changed = Math.abs(next.pageHeightDp - cachedMetrics.pageHeightDp) >= METRIC_CHANGE_EPSILON_DP
                || Math.abs(next.bottomReserveDp - cachedMetrics.bottomReserveDp) >= METRIC_CHANGE_EPSILON_DP
                || Math.abs(next.feedWidthDp - cachedMetrics.feedWidthDp) >= METRIC_CHANGE_EPSILON_DP
                || Math.abs(next.stablePageHeightDp - cachedMetrics.stablePageHeightDp) >= METRIC_CHANGE_EPSILON_DP
                || next.bookSpreadWindow != cachedMetrics.bookSpreadWindow;
        if (changed) {
            cachedMetrics = next;
            if (notifyIfChanged) {
                postLayoutBump();
                AmbientCardLight.requestRedraw();
                if (canWindowShowComments(next)) {
                    requestFocusedTopCommentIfEligible();
                }
            }
        }
    }

    /**
     * Computes the exact visible post height and the pure-black bottom reserve that sits behind
     * the Prev/Next dock and bottom navigation bar so the next post never peeks in — even when the
     * top bar collapses or the post sits at {@code feedTopPx} with zero offset. Keeping
     * {@code pageHeightDp + bottomReserveDp} independent of both {@code topOffsetPx} and
     * {@code dockTopPx} prevents scroll jumps when either bar hides or reappears, while
     * {@code stablePageHeightDp} uses the collapsed-bar bounds so Book-Spread never flips.
     */
    static PageMetrics computePageMetrics(float feedTopPx, float feedHeightPx,
                                          float topOffsetPx, float stableTopOffsetPx,
                                          float dockTopPx, float hiddenDockTopPx,
                                          float windowWidthPx, float windowHeightPx,
                                          float feedWidthPx, float density) {
        final float safeDensity = density > 0f ? density : 1f;
        final float safeTopOffsetPx = Math.max(0f, topOffsetPx);
        final float safeStableTopOffsetPx = Math.max(0f, stableTopOffsetPx);
        final float feedBottomPx = feedTopPx + Math.max(0f, feedHeightPx);
        final float coverBottomPx = Math.max(feedBottomPx, windowHeightPx);
        final float visibleTopPx = feedTopPx + safeTopOffsetPx;
        final float stableVisibleTopPx = feedTopPx + safeStableTopOffsetPx;
        final float usableBottomPx = Math.min(feedBottomPx, dockTopPx);
        final float stableBottomPx = Math.min(feedBottomPx, hiddenDockTopPx);

        final float rawPageDp = (usableBottomPx - visibleTopPx) / safeDensity;
        final float pageHeightDp = Math.max(MIN_PAGE_HEIGHT_DP, rawPageDp);
        final float stablePageHeightDp = Math.max(
                MIN_PAGE_HEIGHT_DP, (stableBottomPx - stableVisibleTopPx) / safeDensity);
        final float reservePx = Math.max(0f, coverBottomPx - usableBottomPx) + safeTopOffsetPx;
        final float bottomReserveDp = reservePx / safeDensity + BOTTOM_RESERVE_CUSHION_DP;
        final float feedWidthDp = Math.max(0f, feedWidthPx) / safeDensity;
        final boolean bookSpreadWindow = OneCardBookSpread.isWindowEligible(
                windowWidthPx / safeDensity, windowHeightPx / safeDensity, feedWidthDp, pageHeightDp);
        return new PageMetrics(
                pageHeightDp,
                bottomReserveDp,
                feedWidthDp,
                stablePageHeightDp,
                pageHeightDp < COMPACT_PAGE_HEIGHT_DP,
                pageHeightDp < TIGHT_PAGE_HEIGHT_DP,
                bookSpreadWindow
        );
    }

    private static float resolveShownTopOffsetPx(float feedTopPx, float density,
                                                 @Nullable ActiveFeed active) {
        // Only edge-to-edge feeds draw behind the status/top bar; subreddit and custom feeds that
        // already start below their header must not inherit the Home feed's cached offset.
        final boolean edgeToEdge = isFeedEdgeToEdge(feedTopPx, density);
        if (active != null) {
            final int viewportStart = active.state.patch_getViewportStart();
            final float fromPadding = Math.max(0, -viewportStart);
            if (active.contentOffsetTopDp >= 0f) {
                if (edgeToEdge) {
                    lastEdgeToEdgeOffsetTopDp = active.contentOffsetTopDp;
                }
                return Math.max(fromPadding, active.contentOffsetTopDp * density);
            }
            if (fromPadding > 0f) {
                return fromPadding;
            }
            if (!edgeToEdge) {
                return 0f;
            }
        }
        if (!edgeToEdge) {
            return 0f;
        }
        if (lastEdgeToEdgeOffsetTopDp >= 0f) {
            return lastEdgeToEdgeOffsetTopDp * density;
        }
        // Before an edge-to-edge feed reports its offset, reserve the status bar and top app bar.
        return Math.max(0f, systemTopPx - feedTopPx) + FALLBACK_TOP_BAR_DP * density;
    }

    private static float getSafeDensity() {
        final float density = ComposeUtils.getDensity();
        return density > 0f ? density : Resources.getSystem().getDisplayMetrics().density;
    }

    private static void readLayoutTick() {
        if (layoutTickState == null) {
            layoutTickState = (MutableState) ComposeUtils.newMutableState(layoutTick);
        }
        if (layoutTickState != null) {
            layoutTickState.patch_getValue();
        }
    }

    private static void postLayoutBump() {
        if (layoutBumpPosted) {
            return;
        }
        layoutBumpPosted = true;
        MAIN_HANDLER.post(BUMP_LAYOUT_TICK);
    }

    private static void runBumpLayoutTick() {
        layoutBumpPosted = false;
        try {
            if (layoutTickState != null) {
                layoutTickState.patch_setValue(++layoutTick);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch runBumpLayoutTick failure", ex);
        }
    }

    // endregion

    // region Post unit composition hooks.

    /**
     * Injection point. Called in FeedPostSection right before RoundedPostCardsPatch's consecutive
     * getOuterModifier / getCardShape / getCardColor / clipCard calls.
     */
    public static void onBeginPostUnit(@Nullable Object postSection, @Nullable Object feedContext) {
        if (!isEnabled()) {
            return;
        }
        try {
            pendingOneCardPost = isOneCardContext(feedContext);
            pendingPostKey = pendingOneCardPost && postSection instanceof PostSectionAccess access
                    ? access.patch_getOneCardLinkId()
                    : null;
        } catch (Exception ex) {
            pendingOneCardPost = false;
            pendingPostKey = null;
            Logger.printException(() -> "OneCardFeedPatch onBeginPostUnit failure", ex);
        }
    }

    static boolean isCurrentPostOneCard() {
        return isEnabled() && pendingOneCardPost;
    }

    @Nullable
    static String consumePendingPostKey() {
        String key = pendingPostKey;
        pendingOneCardPost = false;
        pendingPostKey = null;
        return key;
    }

    /**
     * Injection point. Called inside FeedPostSection's restart group before reading its sections.
     *
     * @return True to route this post through the per-section Box branch.
     */
    public static boolean preparePost(@Nullable Object postSection, @Nullable Object feedContext) {
        if (!isEnabled() || !(postSection instanceof PostSectionAccess access)) {
            return false;
        }
        try {
            if (!isOneCardContext(feedContext)) {
                postLayouts.remove(postSection);
                if (lastPostRef == postSection) {
                    lastPostRef = null;
                    lastPostInfo = null;
                }
                return false;
            }

            // Subscribe this post's restart group to rotation and fold/unfold metric changes.
            readLayoutTick();

            List<Object> sections = readSections(access);
            List<Object> reordered = reorderSections(sections);
            if (reordered != null) {
                access.patch_setOneCardSections(reordered.toArray());
                sections = reordered;
            }

            final String fullId = OneCardTopComment.normalizeFullId(access.patch_getOneCardLinkId());
            PostLayoutInfo info = analyzePost(sections, fullId);
            postLayouts.put(postSection, info);
            lastPostRef = postSection;
            lastPostInfo = info;
            lastConfiguredSpreadDp = AmbientCardLight.getConfiguredSpreadDp();
            lastBookSpreadEnabled = isBookSpreadEnabled();

            final PageMetrics metrics = getPageMetrics();
            final float spreadDp = computeEffectiveGlowSpreadDp(lastConfiguredSpreadDp, metrics);
            final boolean isSplit = shouldUseBookSpread(info, metrics, lastConfiguredSpreadDp, lastBookSpreadEnabled);
            final boolean canShow = canShowTopComments(info, metrics, spreadDp, isSplit);

            if (fullId != null) {
                if (canShow) {
                    topCommentEligiblePosts.add(fullId);
                    if (fullId.equals(focusedPostKey)) {
                        OneCardTopComment.requestIfNeeded(fullId);
                    }
                } else {
                    topCommentEligiblePosts.remove(fullId);
                }
                if (!isSplit) {
                    OneCardBookSpread.clearSplitLayout(fullId);
                }
            }

            final Boolean hasVisual = info.hasMedia || info.hasFlex;
            final Boolean splitActive = isSplit
                    && isSplitLayoutActive(info, metrics, lastConfiguredSpreadDp, spreadDp);
            for (int i = 0; i < sections.size(); i++) {
                Object section = unwrapSection(sections.get(i));
                if (section instanceof TitleSection || section instanceof BodyTextSection) {
                    textSectionHasMedia.put(section, hasVisual);
                    textSectionIsSplit.put(section, splitActive);
                }
            }
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch preparePost failure", ex);
            return false;
        }
    }

    /**
     * Injection point. Sizes the post Column to the exact visible page height plus a bottom
     * reserve covering the dock and bottom navigation bar so the next post stays off-screen.
     */
    public static Object getColumnModifier(Object modifier, @Nullable Object postSection) {
        if (!isEnabled() || getPostInfo(postSection) == null) {
            return modifier;
        }
        try {
            PageMetrics metrics = getPageMetrics();
            final float topPad = getColumnTopPadDp(metrics.compact);
            final float bottomPad = getColumnBottomPadDp(metrics.compact);

            Object result = modifier;
            if (metrics.bottomReserveDp > 0f) {
                result = ((Modifier) result).patch_padding(0f, 0f, 0f, metrics.bottomReserveDp);
            }
            result = ((OneCardModifier) result).patch_height(metrics.pageHeightDp);
            return ((Modifier) result).patch_padding(0f, topPad, 0f, bottomPad);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getColumnModifier failure", ex);
            return modifier;
        }
    }

    /**
     * Injection point. Replaces Arrangement.Top with {@link BalancedArrangement} on One Card posts.
     */
    public static Object getColumnArrangement(Object arrangement, @Nullable Object postSection) {
        if (!isEnabled()) {
            return arrangement;
        }
        PostLayoutInfo info = getPostInfo(postSection);
        if (info == null) {
            return arrangement;
        }
        try {
            PageMetrics metrics = getPageMetrics();
            OneCardTopComment.CommentPlan commentPlan = computeCommentPlan(info, metrics);
            return new BalancedArrangement(info.heroStart, info.heroEnd, metrics.compact, commentPlan);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getColumnArrangement failure", ex);
            return arrangement;
        }
    }

    /**
     * Injection point. Wraps the post Column's {@code MeasurePolicy} with
     * {@link OneCardBookSpread.BookSpreadMeasurePolicy} on wide horizontal screens when splitting
     * keeps the post and its media spacious and unshrunk.
     */
    public static Object getColumnMeasurePolicy(Object policy, @Nullable Object postSection) {
        if (!isEnabled() || !(policy instanceof OneCardBookSpread.MeasurePolicyAccess)) {
            return policy;
        }
        PostLayoutInfo info = getPostInfo(postSection);
        if (info == null) {
            return policy;
        }
        try {
            final PageMetrics metrics = getPageMetrics();
            final float configuredSpreadDp = AmbientCardLight.getConfiguredSpreadDp();
            if (!shouldUseBookSpread(info, metrics, configuredSpreadDp, isBookSpreadEnabled())) {
                OneCardBookSpread.clearSplitLayout(info.fullId);
                return policy;
            }

            final float spreadDp = computeEffectiveGlowSpreadDp(configuredSpreadDp, metrics);
            final SplitSizing sizing = computeStableSplitSizing(info, metrics, configuredSpreadDp);
            final float density = getSafeDensity();
            final float commentWidthDp = OneCardBookSpread.estimateCommentWidthDp(
                    metrics.feedWidthDp, sizing.leftFraction(), spreadDp, density,
                    info.isCardHero, sizing.naturalHeroWidthDp());
            if (commentWidthDp <= 0f) {
                OneCardBookSpread.clearSplitLayout(info.fullId);
                return policy;
            }

            final float extraGapDp = OneCardTopComment.GAP_ABOVE_DP + OneCardTopComment.GAP_BELOW_DP;
            OneCardTopComment.CommentPlan commentPlan =
                    computeCommentPlanForWidth(info, metrics, true, commentWidthDp, extraGapDp, density);
            final float topPadDp = getColumnTopPadDp(metrics.compact);
            return new OneCardBookSpread.BookSpreadMeasurePolicy(
                    policy, info.fullId, info.splitRoles, info.weightedLeftIndex,
                    sizing.leftFraction(), spreadDp, topPadDp,
                    info.isCardHero, sizing.naturalHeroWidthDp(),
                    metrics.compact, commentPlan);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getColumnMeasurePolicy failure", ex);
            OneCardBookSpread.clearSplitLayout(info.fullId);
            return policy;
        }
    }

    private record SplitSizing(float leftFraction, float naturalHeroWidthDp) {
    }

    /**
     * Computes the Book-Spread spine position and natural media width from
     * {@code metrics.stablePageHeightDp} (collapsible bars hidden) so the spine stays steady and
     * portrait media never gets squeezed when the top or bottom bar hides or reappears.
     */
    private static SplitSizing computeStableSplitSizing(PostLayoutInfo info, PageMetrics metrics,
                                                        float configuredSpreadDp) {
        final float stableH = metrics.stablePageHeightDp;
        final boolean stableCompact = stableH < COMPACT_PAGE_HEIGHT_DP;
        final boolean stableTight = stableH < TIGHT_PAGE_HEIGHT_DP;
        final float stableSpreadDp = computeEffectiveGlowSpreadDp(
                configuredSpreadDp, stableH, stableCompact, stableTight, true);
        final float availHeroHeightDp = OneCardBookSpread.computeSplitAvailHeroHeightDp(
                stableH, stableSpreadDp,
                getColumnTopPadDp(stableCompact), getColumnBottomPadDp(stableCompact));
        final float leftFraction = OneCardBookSpread.getLeftFraction(
                info.isCardHero, info.isCompactCardHero(), info.mediaAspectRatio,
                metrics.feedWidthDp, availHeroHeightDp, stableSpreadDp);
        final float naturalHeroWidthDp = !info.isCardHero && info.mediaAspectRatio > 0f
                ? availHeroHeightDp * info.mediaAspectRatio
                : 0f;
        return new SplitSizing(leftFraction, naturalHeroWidthDp);
    }

    /**
     * Evaluates whether a post should use Book-Spread split. Media sizing is checked strictly
     * against {@code metrics.stablePageHeightDp} (collapsible bars hidden) so showing or hiding
     * the top or bottom bar never flips a post between split and stacked.
     */
    static boolean shouldUseBookSpread(PostLayoutInfo info, PageMetrics metrics,
                                       float configuredSpreadDp, boolean bookSpreadEnabled) {
        if (!bookSpreadEnabled || !metrics.bookSpreadWindow || !info.canBookSpread) {
            return false;
        }
        if (info.isCardHero) {
            return true;
        }
        final float stableH = metrics.stablePageHeightDp;
        final boolean stableCompact = stableH < COMPACT_PAGE_HEIGHT_DP;
        final boolean stableTight = stableH < TIGHT_PAGE_HEIGHT_DP;
        final float stableSpreadDp = computeEffectiveGlowSpreadDp(
                configuredSpreadDp, stableH, stableCompact, stableTight, true);
        final float topGapDp = stableTight ? GLOW_TIGHT_GAP_DP
                : (stableCompact ? GLOW_COMPACT_TOP_GAP_DP : GLOW_TOP_GAP_DP);
        final float bottomGapDp = stableTight ? GLOW_TIGHT_GAP_DP
                : (stableCompact ? GLOW_COMPACT_BOTTOM_GAP_DP : GLOW_BOTTOM_GAP_DP);
        return OneCardBookSpread.shouldSplitMedia(
                info.mediaAspectRatio, metrics.feedWidthDp, stableH,
                stableSpreadDp, topGapDp, bottomGapDp,
                getColumnTopPadDp(stableCompact), getColumnBottomPadDp(stableCompact));
    }

    /**
     * @return True when {@link #getColumnMeasurePolicy} will actually wrap this post in a
     *         Book-Spread split (both eligible and wide enough for the right-pane comment column).
     */
    private static boolean isSplitLayoutActive(PostLayoutInfo info, PageMetrics metrics,
                                               float configuredSpreadDp, float spreadDp) {
        if (!shouldUseBookSpread(info, metrics, configuredSpreadDp, isBookSpreadEnabled())) {
            return false;
        }
        final SplitSizing sizing = computeStableSplitSizing(info, metrics, configuredSpreadDp);
        return OneCardBookSpread.estimateCommentWidthDp(
                metrics.feedWidthDp, sizing.leftFraction(), spreadDp, getSafeDensity(),
                info.isCardHero, sizing.naturalHeroWidthDp()) > 0f;
    }

    static float getColumnTopPadDp(boolean compact) {
        return compact ? COLUMN_COMPACT_PAD_DP : COLUMN_TOP_PAD_DP;
    }

    static float getColumnBottomPadDp(boolean compact) {
        return compact ? COLUMN_COMPACT_PAD_DP : COLUMN_BOTTOM_PAD_DP;
    }

    /**
     * @return True if this post is eligible to fetch and display top-comment cards in the current
     *         layout. Tall stacked photos return false so we skip unnecessary background fetches.
     */
    static boolean canShowTopComments(PostLayoutInfo info, PageMetrics metrics,
                                      float spreadDp, boolean isSplit) {
        if (!info.isTopCommentEligible()) {
            return false;
        }
        if (isSplit) {
            return true;
        }
        if (metrics.compact) {
            return false;
        }
        if (info.isTextOnly || info.isLinkPost || info.mediaAspectRatio <= 0f) {
            return true;
        }
        final float availW = Math.max(0f, metrics.feedWidthDp - SIDE_MARGIN_DP * 2f);
        final float photoH = availW / info.mediaAspectRatio;
        final float minOther = spreadDp * 2f
                + getGlowTopGapDp(metrics) + getGlowBottomGapDp(metrics)
                + COLUMN_TOP_PAD_DP + COLUMN_BOTTOM_PAD_DP
                + MIN_STACKED_MEDIA_CHROME_DP;
        final float needed = OneCardTopComment.getMinCardHeightDp(metrics.feedWidthDp, availW)
                + OneCardTopComment.GAP_ABOVE_DP + OneCardTopComment.GAP_BELOW_DP
                - COMMENT_FETCH_BUFFER_DP;
        return metrics.pageHeightDp - photoH - minOther >= needed;
    }

    private static OneCardTopComment.CommentPlan computeCommentPlan(PostLayoutInfo info, PageMetrics metrics) {
        final float density = getSafeDensity();
        final float cardWidthDp = metrics.feedWidthDp - SIDE_MARGIN_DP * 2f;
        return computeCommentPlanForWidth(info, metrics, false, cardWidthDp, getCommentExtraGapDp(info), density);
    }

    private static OneCardTopComment.CommentPlan computeCommentPlanForWidth(
            PostLayoutInfo info, PageMetrics metrics, boolean isSplit,
            float cardWidthDp, float extraGapDp, float density) {
        if ((!isSplit && metrics.compact) || !info.isTopCommentEligible() || info.fullId == null) {
            return OneCardTopComment.CommentPlan.NONE;
        }
        List<OneCardTopComment.TopComment> comments = OneCardTopComment.getCached(info.fullId);
        if (comments.isEmpty()) {
            return OneCardTopComment.CommentPlan.NONE;
        }
        return OneCardTopComment.estimatePlanDp(
                comments, metrics.feedWidthDp, cardWidthDp, extraGapDp, density);
    }

    private static float getCommentExtraGapDp(PostLayoutInfo info) {
        // Card-hero boxes already include (glowSpread + GLOW_BOTTOM_GAP_DP) bottom padding, so only
        // reserve the extra margin above the first comment card plus the gap below the last one.
        if (info.isCardHero) {
            final float extraAbove = Math.max(0f, OneCardTopComment.GAP_ABOVE_DP - GLOW_BOTTOM_GAP_DP);
            return extraAbove + OneCardTopComment.GAP_BELOW_DP;
        }
        return OneCardTopComment.GAP_ABOVE_DP + OneCardTopComment.GAP_BELOW_DP;
    }

    /**
     * Injection point. Applies sizing, aspect-ratio framing, rounded clipping, and hero tracking
     * to each section's wrapper Box inside the post Column.
     */
    public static Object getSectionBoxModifier(Object modifier,
                                               @Nullable Object section,
                                               @Nullable Object postSection) {
        if (!isEnabled() || section == null) {
            return modifier;
        }
        PostLayoutInfo info = getPostInfo(postSection);
        if (info == null) {
            return modifier;
        }
        try {
            PageMetrics metrics = getPageMetrics();
            final boolean trackCommentBounds = info.isTopCommentEligible();
            final Object unwrapped = unwrapSection(section);
            if (unwrapped instanceof AwardsSection) {
                Object collapsed = ((OneCardModifier) modifier).patch_height(0f);
                Object shape = getRectShape();
                return shape != null ? ((Modifier) collapsed).patch_clip(shape) : collapsed;
            }
            if (unwrapped instanceof MediaSection) {
                return buildMediaBoxModifier(modifier, unwrapped, info, metrics);
            }
            // Check card-hero before FlexSection because LinkCardSection extends FlexSection.
            if (info.isInCardHero(section, unwrapped)) {
                return buildCardHeroBoxModifier(modifier, section, unwrapped, info, metrics);
            }
            if (info.afterFooterSections != null && info.afterFooterSections.contains(section)) {
                return modifier;
            }
            if (unwrapped instanceof FlexSection) {
                return buildFlexBoxModifier(modifier, metrics, trackCommentBounds);
            }
            if (unwrapped instanceof FooterSection) {
                return trackCommentBounds
                        ? AmbientCardLight.trackOneCardNode(modifier, AmbientCardLight.ONE_CARD_ROLE_FOOTER)
                        : modifier;
            }
            if (unwrapped instanceof TitleSection) {
                final float topPad = metrics.compact ? 2f : 4f;
                Object result = ((OneCardModifier) modifier).patch_fillMaxWidth();
                result = ((Modifier) result).patch_padding(0f, topPad, 0f, 0f);
                return trackCommentBounds
                        ? AmbientCardLight.trackOneCardNode(result, AmbientCardLight.ONE_CARD_ROLE_CONTENT)
                        : result;
            }
            if (unwrapped instanceof BodyTextSection) {
                Object result = ((OneCardModifier) modifier).patch_fillMaxWidth();
                return trackCommentBounds
                        ? AmbientCardLight.trackOneCardNode(result, AmbientCardLight.ONE_CARD_ROLE_CONTENT)
                        : result;
            }
            if (unwrapped instanceof FlairSection && trackCommentBounds) {
                return AmbientCardLight.trackOneCardNode(modifier, AmbientCardLight.ONE_CARD_ROLE_CONTENT);
            }
            return modifier;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getSectionBoxModifier failure", ex);
            return modifier;
        }
    }

    static float getGlowTopGapDp(PageMetrics metrics) {
        return metrics.tight ? GLOW_TIGHT_GAP_DP
                : (metrics.compact ? GLOW_COMPACT_TOP_GAP_DP : GLOW_TOP_GAP_DP);
    }

    static float getGlowBottomGapDp(PageMetrics metrics) {
        return metrics.tight ? GLOW_TIGHT_GAP_DP
                : (metrics.compact ? GLOW_COMPACT_BOTTOM_GAP_DP : GLOW_BOTTOM_GAP_DP);
    }

    private static float getHeroTopPadDp(float spreadDp, PageMetrics metrics, boolean isSplit) {
        return isSplit
                ? OneCardBookSpread.computeSplitHeroPadDp(spreadDp, getColumnTopPadDp(metrics.compact))
                : spreadDp + getGlowTopGapDp(metrics);
    }

    private static float getHeroBottomPadDp(float spreadDp, PageMetrics metrics, boolean isSplit) {
        return isSplit
                ? OneCardBookSpread.computeSplitHeroPadDp(spreadDp, getColumnBottomPadDp(metrics.compact))
                : spreadDp + getGlowBottomGapDp(metrics);
    }

    private static Object buildMediaBoxModifier(Object modifier, Object section,
                                                PostLayoutInfo info, PageMetrics metrics) {
        // Reserve the glow spread outside the framed media Box. In stacked mode, also keep text
        // breathing room before the header and title; in Book-Spread, the left pane holds only the
        // hero so it can expand vertically while keeping the glow unclipped and above the dock.
        final float configuredSpreadDp = AmbientCardLight.getConfiguredSpreadDp();
        final float spreadDp = computeEffectiveGlowSpreadDp(configuredSpreadDp, metrics);
        final boolean isSplit = isSplitLayoutActive(info, metrics, configuredSpreadDp, spreadDp);
        final float topPad = getHeroTopPadDp(spreadDp, metrics, isSplit);
        final float bottomPad = getHeroBottomPadDp(spreadDp, metrics, isSplit);
        Object result = applyWeight(modifier, 1f, false);
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        result = ((Modifier) result).patch_padding(SIDE_MARGIN_DP, topPad, SIDE_MARGIN_DP, bottomPad);
        // Reset min constraints to 0 and center the photo so aspectRatio can shrink width for tall
        // images in landscape and shrink height for wide images in portrait.
        result = ((OneCardModifier) result).patch_wrapContentCenter();

        final float aspectRatio = getMediaAspectRatio(section);
        if (aspectRatio > 0f) {
            result = ((OneCardModifier) result).patch_aspectRatio(aspectRatio);
        }

        result = AmbientCardLight.trackOneCardNode(result, AmbientCardLight.ONE_CARD_ROLE_MEDIA);
        Object shape = getHeroShape();
        return shape != null ? ((Modifier) result).patch_clip(shape) : result;
    }

    private static Object buildFlexBoxModifier(Object modifier, PageMetrics metrics, boolean trackContent) {
        final float verticalPad = metrics.compact ? FLEX_COMPACT_VERTICAL_PAD_DP : FLEX_VERTICAL_PAD_DP;
        Object result = applyWeight(modifier, 1f, false);
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        result = ((Modifier) result).patch_padding(0f, verticalPad, 0f, verticalPad);
        if (trackContent) {
            result = AmbientCardLight.trackOneCardNode(result, AmbientCardLight.ONE_CARD_ROLE_CONTENT);
        }
        Object shape = getRectShape();
        return shape != null ? ((Modifier) result).patch_clip(shape) : result;
    }

    private static Object buildCardHeroBoxModifier(Object modifier, Object section,
                                                   @Nullable Object unwrapped,
                                                   PostLayoutInfo info, PageMetrics metrics) {
        final boolean isFirst = section == info.firstCardSection;
        final boolean isLast = section == info.lastCardSection;
        final boolean isWeighted = section == info.weightedCardSection;
        final float configuredSpreadDp = AmbientCardLight.getConfiguredSpreadDp();
        final float spreadDp = computeEffectiveGlowSpreadDp(configuredSpreadDp, metrics);
        final boolean isSplit = isSplitLayoutActive(info, metrics, configuredSpreadDp, spreadDp);
        final float outerTopGap = getHeroTopPadDp(spreadDp, metrics, isSplit);
        final float outerBottomGap = getHeroBottomPadDp(spreadDp, metrics, isSplit);
        final float innerVPad = metrics.compact
                ? CARD_HERO_COMPACT_VERTICAL_PAD_DP
                : (unwrapped instanceof LinkCardSection
                        ? LINK_CARD_INNER_VERTICAL_PAD_DP
                        : CARD_HERO_INNER_VERTICAL_PAD_DP);

        Object result = isWeighted ? applyWeight(modifier, 1f, false) : modifier;
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        // Align the outer edge with AmbientCardLight's [SIDE_MARGIN_DP, width - SIDE_MARGIN_DP]
        // card rect; Reddit's own section padding supplies the inner horizontal breathing room.
        result = ((Modifier) result).patch_padding(
                SIDE_MARGIN_DP, isFirst ? outerTopGap : 0f,
                SIDE_MARGIN_DP, isLast ? outerBottomGap : 0f);
        // Track outside the inner padding so the rounded card rim wraps the whole padded box
        // while Column guarantees the glow never overlaps the header, top comments, or action bar.
        result = AmbientCardLight.trackOneCardNode(result, AmbientCardLight.ONE_CARD_ROLE_TEXT);
        Object outerClip = (isFirst && isLast) ? getHeroShape() : getRectShape();
        if (outerClip != null) {
            result = ((Modifier) result).patch_clip(outerClip);
        }
        if (isFirst || isLast) {
            result = ((Modifier) result).patch_padding(
                    0f, isFirst ? innerVPad : 0f, 0f, isLast ? innerVPad : 0f);
            if (isWeighted) {
                Object innerClip = getRectShape();
                if (innerClip != null) {
                    result = ((Modifier) result).patch_clip(innerClip);
                }
            }
        }
        return result;
    }

    private static Object applyWeight(Object modifier, float weight, boolean fill) {
        Object weightMod = ComposeUtils.newWeightModifier(weight, fill);
        return weightMod != null ? ((Modifier) modifier).patch_then(weightMod) : modifier;
    }

    @Nullable
    private static Object getHeroShape() {
        if (heroShape == null) {
            heroShape = ComposeUtils.newRoundedCornerShape(HERO_CORNER_DP);
        }
        return heroShape;
    }

    @Nullable
    private static Object getRectShape() {
        if (rectShape == null) {
            rectShape = ComposeUtils.newRoundedCornerShape(0f);
        }
        return rectShape;
    }

    @Nullable
    private static PostLayoutInfo getPostInfo(@Nullable Object postSection) {
        if (postSection == null) {
            return null;
        }
        if (postSection == lastPostRef) {
            return lastPostInfo;
        }
        return postLayouts.get(postSection);
    }

    private static boolean isOneCardContext(@Nullable Object feedContext) {
        if (!(feedContext instanceof FeedContext context)) {
            return false;
        }
        VisibilityFlow flow = context.patch_getFeedVisibilityFlow();
        if (flow == null) {
            return false;
        }
        String typeName = feedTypesByFlow.get(flow);
        return typeName != null && ONE_CARD_FEED_TYPES.contains(typeName);
    }

    // endregion

    // region Section ordering and analysis.

    private static List<Object> readSections(PostSectionAccess access) {
        Object raw = access.patch_getOneCardSections();
        if (!(raw instanceof Iterable<?> iterable)) {
            return Collections.emptyList();
        }
        List<Object> list = new ArrayList<>();
        for (Object item : iterable) {
            list.add(item);
        }
        return list;
    }

    /**
     * Moves the title (and flairs) immediately after the last primary media section and before
     * any caption/body text. Returns {@code null} if the post has no primary media or is already
     * in the desired order.
     */
    @Nullable
    static List<Object> reorderSections(List<Object> original) {
        int lastMediaIndex = -1;
        for (int i = 0; i < original.size(); i++) {
            if (unwrapSection(original.get(i)) instanceof MediaSection) {
                lastMediaIndex = i;
            }
        }
        if (lastMediaIndex < 0) {
            return null;
        }

        List<Object> titles = new ArrayList<>(1);
        List<Object> flairs = new ArrayList<>(1);
        List<Object> others = new ArrayList<>(original.size());
        int insertAfter = -1;
        for (int i = 0; i < original.size(); i++) {
            Object raw = original.get(i);
            Object section = unwrapSection(raw);
            if (section instanceof TitleSection) {
                titles.add(raw);
            } else if (section instanceof FlairSection) {
                flairs.add(raw);
            } else {
                others.add(raw);
                if (section instanceof MediaSection) {
                    insertAfter = others.size();
                }
            }
        }
        if ((titles.isEmpty() && flairs.isEmpty()) || insertAfter < 0) {
            return null;
        }

        List<Object> result = new ArrayList<>(original.size());
        result.addAll(others.subList(0, insertAfter));
        result.addAll(titles);
        result.addAll(flairs);
        result.addAll(others.subList(insertAfter, others.size()));

        for (int i = 0; i < original.size(); i++) {
            if (result.get(i) != original.get(i)) {
                return result;
            }
        }
        return null;
    }

    @Nullable
    private static Object unwrapSection(@Nullable Object section) {
        Object current = section;
        for (int depth = 0; depth < 4 && current instanceof SectionWrapper wrapper; depth++) {
            Object inner = wrapper.patch_getWrappedSection();
            if (inner == null || inner == current) {
                break;
            }
            current = inner;
        }
        return current;
    }

    private static boolean isSubstantiveTextSection(@Nullable Object section) {
        return section instanceof TitleSection || section instanceof BodyTextSection;
    }

    private static boolean isCardHeroSection(@Nullable Object section) {
        return isSubstantiveTextSection(section)
                || section instanceof FlairSection
                || section instanceof LinkCardSection;
    }

    static PostLayoutInfo analyzePost(List<Object> sections, @Nullable String fullId) {
        int firstVisual = -1;
        int lastVisual = -1;
        int firstText = -1;
        int lastText = -1;
        int firstCard = -1;
        int lastCard = -1;
        int firstMediaIndex = -1;
        float firstMediaRatio = 0f;
        int firstLinkCardIndex = -1;
        int firstBodyTextIndex = -1;
        int firstFooterAfterContent = -1;
        boolean hasMedia = false;
        boolean hasNonLinkMedia = false;
        boolean hasMediaLink = false;
        boolean hasFlex = false;
        boolean hasLinkCard = false;
        boolean hasNonLinkFlex = false;
        boolean hasSubstantiveText = false;
        boolean seenFooter = false;
        Object firstLinkCard = null;
        Object firstBodyText = null;
        Set<Object> afterFooterSections = null;

        for (int i = 0; i < sections.size(); i++) {
            Object raw = sections.get(i);
            Object section = unwrapSection(raw);
            if (section == null || section instanceof HeaderSection) {
                continue;
            }
            if (section instanceof FooterSection) {
                // Once post content has started, never let anything after the footer (such as
                // empty/unsupported SDUI cells) pull the action bar inside the hero card.
                if (firstCard >= 0 || firstVisual >= 0) {
                    if (firstFooterAfterContent < 0) {
                        firstFooterAfterContent = i;
                    }
                    seenFooter = true;
                }
                continue;
            }
            if (seenFooter) {
                if (isCardHeroSection(section)) {
                    if (afterFooterSections == null) {
                        afterFooterSections = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                    }
                    afterFooterSections.add(raw);
                }
                continue;
            }

            if (section instanceof MediaSection) {
                hasMedia = true;
                if (firstMediaIndex < 0) {
                    firstMediaIndex = i;
                    firstMediaRatio = getMediaAspectRatio(section);
                }
                if (section instanceof MediaLinkSection) {
                    hasMediaLink = true;
                } else {
                    hasNonLinkMedia = true;
                }
                if (firstVisual < 0) firstVisual = i;
                lastVisual = i;
            } else if (section instanceof FlexSection) {
                hasFlex = true;
                if (section instanceof LinkCardSection) {
                    hasLinkCard = true;
                    if (firstLinkCard == null) {
                        firstLinkCard = raw;
                        firstLinkCardIndex = i;
                    }
                    if (firstCard < 0) firstCard = i;
                    lastCard = i;
                } else {
                    hasNonLinkFlex = true;
                }
                if (firstVisual < 0) firstVisual = i;
                lastVisual = i;
            } else if (isSubstantiveTextSection(section)) {
                hasSubstantiveText = true;
                if (section instanceof BodyTextSection && firstBodyText == null) {
                    firstBodyText = raw;
                    firstBodyTextIndex = i;
                }
                if (firstText < 0) firstText = i;
                lastText = i;
                if (firstCard < 0) firstCard = i;
                lastCard = i;
            } else if (section instanceof FlairSection) {
                // Flairs belong inside the post's card, but a lone flair must never glow on its own.
                if (firstText < 0) firstText = i;
                lastText = i;
                if (firstCard < 0) firstCard = i;
                lastCard = i;
            }
            // Unrecognized sections (such as invisible EmptyElement or UnsupportedCellSection)
            // are intentionally ignored so they never stretch the card or block top comments.
        }

        final boolean hasSubstantiveCard = hasSubstantiveText || hasLinkCard;
        final boolean isCardHero = !hasMedia && !hasNonLinkFlex && hasSubstantiveCard && firstCard >= 0;
        final boolean isTextOnly = !hasMedia && !hasFlex && hasSubstantiveText;
        final boolean isLinkPost = (hasLinkCard || hasMediaLink) && !hasNonLinkMedia && !hasNonLinkFlex;
        final boolean isMediaPost = hasMedia && !hasNonLinkFlex;

        final int heroStart;
        final int heroEnd;
        if (isCardHero) {
            heroStart = firstCard;
            heroEnd = lastCard;
        } else if ((isLinkPost || isMediaPost) && firstVisual >= 0) {
            // Keep a media or media-link post's hero, title, flair, and caption together so any
            // spare vertical space stays in one clean band below it for the top-comment cards.
            heroStart = firstText >= 0 ? Math.min(firstVisual, firstText) : firstVisual;
            heroEnd = lastText >= 0 ? Math.max(lastVisual, lastText) : lastVisual;
        } else if (firstVisual >= 0) {
            heroStart = firstVisual;
            heroEnd = lastVisual;
        } else {
            heroStart = -1;
            heroEnd = -1;
        }

        final Object firstCardObj = isCardHero ? sections.get(firstCard) : null;
        final Object lastCardObj = isCardHero ? sections.get(lastCard) : null;
        // Weight at most one section inside the card so Compose never splits maxHeight 50/50
        // between a link card and a short caption (already capped to CAPTION_MAX_LINES).
        final Object weightedCard = hasLinkCard ? firstLinkCard : firstBodyText;

        final byte[] splitRoles;
        final int weightedLeftIndex;
        final boolean canBookSpread;
        if (isCardHero || isMediaPost) {
            splitRoles = buildSplitRoles(sections, isCardHero, firstCard, lastCard, firstFooterAfterContent);
            weightedLeftIndex = isCardHero
                    ? (hasLinkCard ? firstLinkCardIndex : firstBodyTextIndex)
                    : firstMediaIndex;
            canBookSpread = hasBothPanes(splitRoles);
        } else {
            splitRoles = EMPTY_SPLIT_ROLES;
            weightedLeftIndex = -1;
            canBookSpread = false;
        }

        return new PostLayoutInfo(fullId, hasMedia, hasFlex, isCardHero, isTextOnly, isLinkPost,
                isMediaPost, firstMediaRatio, heroStart, heroEnd, firstCardObj, lastCardObj,
                weightedCard, afterFooterSections, splitRoles, weightedLeftIndex, canBookSpread);
    }

    /**
     * Assigns each section Box (in 1-to-1 order with {@code sections}) to the left hero page, the
     * upper right page (header/title/flair/caption), or the lower right page (footer action bar).
     */
    private static byte[] buildSplitRoles(List<Object> sections, boolean isCardHero,
                                          int firstCard, int lastCard, int firstFooterAfterContent) {
        final byte[] roles = new byte[sections.size()];
        for (int i = 0; i < sections.size(); i++) {
            if (isCardHero && i >= firstCard && i <= lastCard) {
                roles[i] = OneCardBookSpread.SLOT_LEFT;
            } else if (firstFooterAfterContent >= 0 && i >= firstFooterAfterContent) {
                roles[i] = OneCardBookSpread.SLOT_RIGHT_BOTTOM;
            } else if (!isCardHero && isLeftPaneMediaSection(unwrapSection(sections.get(i)))) {
                roles[i] = OneCardBookSpread.SLOT_LEFT;
            } else {
                roles[i] = OneCardBookSpread.SLOT_RIGHT_TOP;
            }
        }
        return roles;
    }

    private static boolean isLeftPaneMediaSection(@Nullable Object section) {
        return section instanceof MediaSection || section instanceof LinkCardSection;
    }

    private static boolean hasBothPanes(byte[] roles) {
        boolean hasLeft = false;
        boolean hasRight = false;
        for (byte role : roles) {
            if (role == OneCardBookSpread.SLOT_LEFT) {
                hasLeft = true;
            } else {
                hasRight = true;
            }
        }
        return hasLeft && hasRight;
    }

    static final class PostLayoutInfo {
        @Nullable
        final String fullId;
        final boolean hasMedia;
        final boolean hasFlex;
        final boolean isCardHero;
        final boolean isTextOnly;
        final boolean isLinkPost;
        final boolean isMediaPost;
        final float mediaAspectRatio;
        final int heroStart;
        final int heroEnd;
        @Nullable
        final Object firstCardSection;
        @Nullable
        final Object lastCardSection;
        @Nullable
        final Object weightedCardSection;
        @Nullable
        private final Set<Object> afterFooterSections;
        final byte[] splitRoles;
        final int weightedLeftIndex;
        final boolean canBookSpread;

        PostLayoutInfo(@Nullable String fullId, boolean hasMedia, boolean hasFlex,
                       boolean isCardHero, boolean isTextOnly, boolean isLinkPost,
                       boolean isMediaPost, float mediaAspectRatio,
                       int heroStart, int heroEnd,
                       @Nullable Object firstCardSection, @Nullable Object lastCardSection,
                       @Nullable Object weightedCardSection,
                       @Nullable Set<Object> afterFooterSections,
                       byte[] splitRoles, int weightedLeftIndex, boolean canBookSpread) {
            this.fullId = fullId;
            this.hasMedia = hasMedia;
            this.hasFlex = hasFlex;
            this.isCardHero = isCardHero;
            this.isTextOnly = isTextOnly;
            this.isLinkPost = isLinkPost;
            this.isMediaPost = isMediaPost;
            this.mediaAspectRatio = mediaAspectRatio;
            this.heroStart = heroStart;
            this.heroEnd = heroEnd;
            this.firstCardSection = firstCardSection;
            this.lastCardSection = lastCardSection;
            this.weightedCardSection = weightedCardSection;
            this.afterFooterSections = afterFooterSections;
            this.splitRoles = splitRoles;
            this.weightedLeftIndex = weightedLeftIndex;
            this.canBookSpread = canBookSpread;
        }

        boolean isInCardHero(Object rawSection, @Nullable Object unwrappedSection) {
            return isCardHero
                    && isCardHeroSection(unwrappedSection)
                    && (afterFooterSections == null || !afterFooterSections.contains(rawSection));
        }

        boolean isCompactCardHero() {
            return isCardHero && weightedCardSection == null;
        }

        boolean isTopCommentEligible() {
            return isTextOnly || isLinkPost || isMediaPost;
        }
    }

    // endregion

    // region Media aspect ratio extraction.

    private static float getMediaAspectRatio(Object section) {
        if (section instanceof ImageSection image) {
            Object data = image.patch_getImageData();
            if (data instanceof ImageElement element) {
                Object source = element.patch_isShowTranslation() && element.patch_getTranslatedPreview() != null
                        ? element.patch_getTranslatedPreview()
                        : element.patch_getPreview();
                return ratioFromSource(source);
            }
        } else if (section instanceof VideoSection video) {
            Object data = video.patch_getVideoData();
            if (data instanceof VideoElement element) {
                float ratio = clampRatio(element.patch_getWidth(), element.patch_getHeight());
                return ratio > 0f ? ratio : ratioFromSource(element.patch_getPreview());
            }
        } else if (section instanceof GallerySection gallery) {
            Object data = gallery.patch_getGalleryData();
            if (data instanceof GalleryElement element) {
                return ratioFromGallery(element);
            }
        } else if (section instanceof YouTubeSection youtube) {
            return clampRatio(youtube.patch_getWidth(), youtube.patch_getHeight());
        } else if (section instanceof MediaLinkSection mediaLink) {
            Object data = mediaLink.patch_getMediaLinkData();
            if (data instanceof MediaLinkElement element) {
                return ratioFromSource(element.patch_getPreview());
            }
        }
        return 0f;
    }

    private static float ratioFromGallery(GalleryElement element) {
        List<?> pages = element.patch_getPages();
        if (pages == null || pages.isEmpty()) {
            return 0f;
        }
        final int selected = Math.max(0, Math.min(element.patch_getSelectedPosition(), pages.size() - 1));
        float ratio = ratioFromGalleryPage(pages.get(selected));
        if (ratio > 0f) {
            return ratio;
        }
        for (int i = 0; i < pages.size(); i++) {
            ratio = ratioFromGalleryPage(pages.get(i));
            if (ratio > 0f) {
                return ratio;
            }
        }
        return 0f;
    }

    private static float ratioFromGalleryPage(@Nullable Object page) {
        return page instanceof GalleryPage galleryPage
                ? ratioFromSource(galleryPage.patch_getMediaSource())
                : 0f;
    }

    private static float ratioFromSource(@Nullable Object source) {
        if (!(source instanceof MediaSource mediaSource)) {
            return 0f;
        }
        Object size = mediaSource.patch_getSize();
        if (!(size instanceof MediaSize mediaSize)) {
            return 0f;
        }
        return clampRatio(mediaSize.patch_getWidth(), mediaSize.patch_getHeight());
    }

    static float clampRatio(int width, int height) {
        if (width <= 0 || height <= 0) {
            return 0f;
        }
        final float ratio = (float) width / (float) height;
        if (Float.isNaN(ratio) || Float.isInfinite(ratio) || ratio <= 0f) {
            return 0f;
        }
        return Math.max(MIN_ASPECT_RATIO, Math.min(ratio, MAX_ASPECT_RATIO));
    }

    // endregion

    // region Text line caps, video resize mode, and bare action bar.

    /**
     * Injection point. Pairs immediately with {@link #capSelectedTitleMaxLines} or
     * {@link #capSelectedPreviewMaxLines} so no extra temp registers are needed in the caller.
     */
    public static void selectTextSection(@Nullable Object section, @Nullable Object feedContext) {
        if (!isEnabled()) {
            return;
        }
        selectedTextSection = section;
        selectedTextContext = feedContext;
    }

    /**
     * Injection point.
     */
    public static int capSelectedTitleMaxLines(int original) {
        if (!isEnabled()) {
            return original;
        }
        Object section = selectedTextSection;
        Object context = selectedTextContext;
        selectedTextSection = null;
        selectedTextContext = null;
        try {
            if (!isOneCardContext(context)) {
                return original;
            }
            readLayoutTick();
            final boolean hasVisual = Boolean.TRUE.equals(textSectionHasMedia.get(section));
            final boolean isSplit = Boolean.TRUE.equals(textSectionIsSplit.get(section));
            return computeTitleMaxLines(hasVisual, isSplit, getPageMetrics());
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch capSelectedTitleMaxLines failure", ex);
            return original;
        }
    }

    /**
     * Injection point.
     */
    public static int capSelectedPreviewMaxLines(int original) {
        if (!isEnabled()) {
            return original;
        }
        Object section = selectedTextSection;
        Object context = selectedTextContext;
        selectedTextSection = null;
        selectedTextContext = null;
        try {
            if (!isOneCardContext(context)) {
                return original;
            }
            readLayoutTick();
            final boolean hasVisual = Boolean.TRUE.equals(textSectionHasMedia.get(section));
            final boolean isSplit = Boolean.TRUE.equals(textSectionIsSplit.get(section));
            return computePreviewMaxLines(hasVisual, isSplit, getPageMetrics());
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch capSelectedPreviewMaxLines failure", ex);
            return original;
        }
    }

    /**
     * Injection point. Gently boosts post title typography on wide unfolded screens so text stays
     * easy to read alongside large media, leaving folded cover screens untouched.
     */
    public static Object scaleSelectedTitleStyle(Object style) {
        return scaleSelectedTextStyle(style);
    }

    /**
     * Injection point. Gently boosts post caption and body preview typography on wide unfolded
     * screens while leaving folded cover screens untouched.
     */
    public static Object scaleSelectedPreviewStyle(Object style) {
        return scaleSelectedTextStyle(style);
    }

    private static Object scaleSelectedTextStyle(Object style) {
        if (!isEnabled()) {
            return style;
        }
        Object context = selectedTextContext;
        selectedTextSection = null;
        selectedTextContext = null;
        try {
            if (!isOneCardContext(context) || !(style instanceof TextStyleAccess textStyle)) {
                return style;
            }
            readLayoutTick();
            PageMetrics metrics = getPageMetrics();
            final float sysFontScale = Resources.getSystem().getConfiguration().fontScale;
            final float scale = computeUnfoldedTextScale(metrics.feedWidthDp, metrics.compact, sysFontScale);
            if (scale <= 1.001f) {
                return style;
            }
            final long oldFontSize = textStyle.patch_getFontSize();
            final long newFontSize = scalePackedTextUnit(oldFontSize, scale);
            if (newFontSize == oldFontSize) {
                return style;
            }
            final long oldLineHeight = textStyle.patch_getLineHeight();
            final long newLineHeight = scalePackedTextUnit(oldLineHeight, scale);
            final int mask = newLineHeight != oldLineHeight
                    ? TEXT_STYLE_MASK_FONT_AND_LINE_HEIGHT
                    : TEXT_STYLE_MASK_FONT_ONLY;
            Object updated = textStyle.patch_withTextSize(newFontSize, newLineHeight, mask);
            return updated != null ? updated : style;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch scaleSelectedTextStyle failure", ex);
            return style;
        }
    }

    static float computeUnfoldedTextScale(float feedWidthDp, boolean compact, float systemFontScale) {
        return TextMetrics.computeUnfoldedTextScale(feedWidthDp, compact, systemFontScale);
    }

    static long scalePackedTextUnit(long packed, float scale) {
        return TextMetrics.scalePackedTextUnit(packed, scale);
    }

    static int computeTitleMaxLines(boolean hasVisual, boolean isSplit, PageMetrics metrics) {
        return TextMetrics.computeTitleMaxLines(hasVisual, isSplit, metrics.compact, metrics.tight);
    }

    static int computePreviewMaxLines(boolean hasVisual, boolean isSplit, PageMetrics metrics) {
        return TextMetrics.computePreviewMaxLines(
                hasVisual, isSplit, metrics.pageHeightDp, metrics.compact, metrics.tight);
    }

    /**
     * Pure typography scaling and line-cap math (kept free of Android static dependencies so it
     * can be verified directly across hundreds of device/post profiles).
     */
    static final class TextMetrics {
        private TextMetrics() {
        }

        static float computeUnfoldedTextScale(float feedWidthDp, boolean compact, float systemFontScale) {
            if (feedWidthDp < LARGE_FEED_WIDTH_DP || compact) {
                return 1f;
            }
            final float safeSys = systemFontScale > 0f ? systemFontScale : 1f;
            final float maxAllowed = Math.max(1f, MAX_EFFECTIVE_FONT_SCALE / safeSys);
            return Math.min(UNFOLDED_TEXT_SCALE, maxAllowed);
        }

        static long scalePackedTextUnit(long packed, float scale) {
            final long type = packed & TEXT_UNIT_TYPE_MASK;
            if (type == 0L || scale <= 0f || Float.isNaN(scale) || Float.isInfinite(scale)) {
                return packed;
            }
            final float value = Float.intBitsToFloat((int) packed);
            if (Float.isNaN(value) || Float.isInfinite(value) || value <= 0f) {
                return packed;
            }
            return type | (Float.floatToRawIntBits(value * scale) & 0xFFFFFFFFL);
        }

        static int computeTitleMaxLines(boolean hasVisual, boolean isSplit,
                                        boolean compact, boolean tight) {
            // In Book-Spread, the right pane does not compete with the photo's height, so media
            // titles can use the same generous line cap as text posts.
            if (hasVisual && !isSplit) {
                return tight ? 1 : (compact ? 2 : 3);
            }
            return tight ? 2 : (compact ? 3 : 5);
        }

        static int computePreviewMaxLines(boolean hasVisual, boolean isSplit,
                                          float pageHeightDp, boolean compact, boolean tight) {
            if (hasVisual) {
                if (isSplit) {
                    if (tight) return 1;
                    if (compact) return 3;
                    return pageHeightDp >= TALL_CAPTION_PAGE_HEIGHT_DP ? MAX_CAPTION_LINES : 4;
                }
                if (tight) return 1;
                if (compact) return CAPTION_MAX_LINES;
                return pageHeightDp >= TALL_STACKED_CAPTION_PAGE_HEIGHT_DP ? 4 : 3;
            }
            if (tight) {
                return 3;
            }
            if (compact) {
                return 5;
            }
            if (pageHeightDp >= EXTRA_TALL_TEXT_PAGE_HEIGHT_DP) {
                return 14;
            }
            return pageHeightDp >= TALL_TEXT_PAGE_HEIGHT_DP ? 11 : 8;
        }
    }

    @SuppressWarnings("SameReturnValue")
    @Nullable
    private static Object getPlainActionButtonAppearance() {
        return null; // Modified during patching.
    }

    @SuppressWarnings("SameReturnValue")
    @Nullable
    private static Object getPlainVoteButtonAppearance() {
        return null; // Modified during patching.
    }

    @SuppressWarnings("SameReturnValue")
    @Nullable
    private static Object getFitVideoResizeMode() {
        return null; // Modified during patching.
    }

    /**
     * Injection point. Keeps Reddit's native {@code 1/N} gallery counter badge visible on
     * multi-photo posts instead of fading it out after 3 seconds (which can expire while a post
     * is still pre-composed off-screen in One Card mode).
     */
    public static boolean shouldKeepGalleryCounterVisible() {
        return isEnabled();
    }

    /**
     * Injection point. Reddit offsets gallery pagination dots by {@code desiredHeight - actualHeight}
     * to lift them above a caption footer (a negative value). When One Card's aspect-ratio Box
     * constrains a gallery shorter than its full-window desired height, that delta turns positive
     * and pushes the dots off the bottom edge; clamp it to {@code <= 0} so dots stay visible.
     */
    public static float clampGalleryIndicatorOffsetDp(float offsetDp) {
        return clampGalleryIndicatorOffsetDp(offsetDp, isEnabled());
    }

    static float clampGalleryIndicatorOffsetDp(float offsetDp, boolean enabled) {
        if (!enabled || Float.isNaN(offsetDp)) {
            return offsetDp;
        }
        return Math.min(0f, offsetDp);
    }

    /**
     * Injection point.
     */
    public static Object getVideoResizeMode(Object original) {
        if (!isEnabled()) {
            return original;
        }
        Object fit = getFitVideoResizeMode();
        return fit != null ? fit : original;
    }

    /**
     * Injection point. Replaces bordered/pill action button styles with Reddit's bare Plain style.
     */
    public static Object getActionButtonAppearance(Object original) {
        if (!shouldReplaceWithBare(original)) {
            return original;
        }
        Object plain = getPlainActionButtonAppearance();
        return plain != null ? plain : original;
    }

    /**
     * Injection point. Replaces bordered/pill vote button styles with Reddit's bare Plain style.
     */
    public static Object getVoteButtonAppearance(Object original) {
        if (!shouldReplaceWithBare(original)) {
            return original;
        }
        Object plain = getPlainVoteButtonAppearance();
        return plain != null ? plain : original;
    }

    private static boolean shouldReplaceWithBare(@Nullable Object appearance) {
        return isEnabled()
                && !isPostDetailShown()
                && appearance instanceof Enum<?> value
                && PILL_APPEARANCES.contains(value.name());
    }

    /**
     * Injection point. Clears the comment row's fill flag so repost/share sit right beside comment
     * on the left, matching the Minimal preset (unless the user flipped the action bar).
     */
    public static boolean shouldFillCommentRow(boolean original) {
        if (!isEnabled() || isPostDetailShown()) {
            return original;
        }
        if (FlipPostActionBarPatch.isPatchIncluded() && FlipPostActionBarPatch.moveVoteButtons()) {
            return original;
        }
        return false;
    }

    /**
     * Injection point. Called at the start of a feed post footer's action bar call (before
     * HidePostButtonsPatch filters its buttons).
     */
    public static void onBeginFeedActionBar(@Nullable Object feedContext) {
        if (!isEnabled()) {
            composingOneCardActionBar = false;
            return;
        }
        try {
            composingOneCardActionBar = isOneCardContext(feedContext);
        } catch (Exception ex) {
            composingOneCardActionBar = false;
            Logger.printException(() -> "OneCardFeedPatch onBeginFeedActionBar failure", ex);
        }
    }

    /**
     * Injection point. Remembers a One Card feed post's vote-click callback so its VoteButtonGroup
     * keeps hiding the downvote button and divider even when it recomposes on its own.
     */
    public static void registerFeedVoteState(@Nullable Object voteState) {
        if (!composingOneCardActionBar || !(voteState instanceof VoteStateAccess access)) {
            return;
        }
        try {
            Object onVoteClick = access.patch_getOnVoteClick();
            if (onVoteClick != null) {
                oneCardVoteClicks.put(onVoteClick, Boolean.TRUE);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch registerFeedVoteState failure", ex);
        }
    }

    /**
     * Injection point. Called right after a feed post footer's action bar call returns (or is skipped).
     */
    public static void onEndFeedActionBar() {
        composingOneCardActionBar = false;
    }

    static boolean isComposingOneCardActionBar() {
        return isEnabled() && composingOneCardActionBar;
    }

    /**
     * Injection point. Called from VoteButtonGroup with its {@code onVoteClick} callback.
     *
     * @return True to hide the divider and downvote button (One Card feed posts only).
     */
    public static boolean shouldHideDownvote(@Nullable Object onVoteClick) {
        return isEnabled() && onVoteClick != null && oneCardVoteClicks.containsKey(onVoteClick);
    }

    // endregion

    // region Prev / Next navigation and dock state.

    static final class FeedPosition {
        final int index;
        final int total;

        FeedPosition(int index, int total) {
            this.index = index;
            this.total = total;
        }
    }

    private static final class ActiveFeed {
        final LazyListState state;
        final float contentOffsetTopDp;

        ActiveFeed(LazyListState state, float contentOffsetTopDp) {
            this.state = state;
            this.contentOffsetTopDp = contentOffsetTopDp;
        }
    }

    @Nullable
    private static ActiveFeed findActiveFeed() {
        Object onScreenState = FeedHookPatch.findOnScreenFeedState();
        if (onScreenState instanceof LazyListState listState && isOneCardListState(listState)) {
            FeedEntry entry = VolumeKeyNavigationPatch.getFeed(listState);
            return new ActiveFeed(listState, entry != null ? entry.contentOffsetTop : -1f);
        }

        FeedEntry main = VolumeKeyNavigationPatch.getMainFeed();
        if (main != null) {
            LazyListState listState = main.get();
            if (listState != null && isOneCardListState(listState)) {
                return new ActiveFeed(listState, main.contentOffsetTop);
            }
        }
        return null;
    }

    private static int computeShownAlignedTopPx(ActiveFeed feed, float density) {
        final int viewportStart = feed.state.patch_getViewportStart();
        if (feed.contentOffsetTopDp > 0f) {
            final int offsetPx = Math.round(feed.contentOffsetTopDp * density);
            return viewportStart + Math.max(offsetPx, Math.max(0, -viewportStart));
        }
        if (feed.contentOffsetTopDp == 0f) {
            return viewportStart + Math.max(0, -viewportStart);
        }
        return 0;
    }

    private static int computeAlignedTopPx(ActiveFeed feed, float density) {
        final int shownTop = computeShownAlignedTopPx(feed, density);
        if (!isHomeTopBarHiddenForFeed(feed.state)) {
            return shownTop;
        }
        final int hiddenTop = feed.state.patch_getViewportStart() + getHiddenTopOffsetPx();
        return Math.min(shownTop, hiddenTop);
    }

    private static int getTotalItemsCount(LazyListState state) {
        return state instanceof LazyListInfo info ? info.patch_getTotalItemsCount() : -1;
    }

    private static int findCurrentIndex(List<?> items, int alignedTopPx) {
        int bestIndex = -1;
        int bestDistance = Integer.MAX_VALUE;
        int fallbackIndex = -1;
        for (Object object : items) {
            LazyListItem item = (LazyListItem) object;
            final int index = item.patch_getIndex();
            if (fallbackIndex < 0) {
                fallbackIndex = index;
            }
            if (item.patch_getSize() <= 0) {
                continue;
            }
            final int distance = Math.abs(item.patch_getOffset() - alignedTopPx);
            if (distance < bestDistance) {
                bestDistance = distance;
                bestIndex = index;
            }
        }
        return bestIndex >= 0 ? bestIndex : fallbackIndex;
    }

    static int computeStepTarget(int currentIndex, int totalCount, boolean forward) {
        final int target = forward ? currentIndex + 1 : currentIndex - 1;
        if (target < 0) {
            return -1;
        }
        if (totalCount > 0 && target >= totalCount) {
            return -1;
        }
        return target;
    }

    static boolean step(boolean forward) {
        try {
            ActiveFeed feed = findActiveFeed();
            if (feed == null) {
                return false;
            }
            List<?> items = feed.state.patch_getVisibleItems();
            if (items.isEmpty()) {
                return false;
            }

            final int top = computeAlignedTopPx(feed, getSafeDensity());
            final long now = SystemClock.uptimeMillis();
            final int currentIndex;
            if (lastSteppedStateRef.get() == feed.state
                    && lastSteppedIndex >= 0
                    && now - lastSteppedAtMs <= RAPID_STEP_WINDOW_MS) {
                currentIndex = lastSteppedIndex;
            } else {
                currentIndex = findCurrentIndex(items, top);
            }
            if (currentIndex < 0) {
                return false;
            }

            final int total = getTotalItemsCount(feed.state);
            int target = computeStepTarget(currentIndex, total, forward);
            while (target >= 0 && isVisibleZeroHeight(items, target)) {
                target = computeStepTarget(target, total, forward);
            }
            if (target < 0) {
                return false;
            }

            suppressScrollDeltaUntilMs = now + NAV_SCROLL_SUPPRESS_MS;
            scrollDeltaAccumPx = 0f;
            feed.state.patch_requestScrollToItem(target, -top);
            lastSteppedStateRef = new WeakReference<>(feed.state);
            lastSteppedIndex = target;
            lastSteppedAtMs = now;
            lastKnownIndex = target;

            setNavBarHidden(forward);
            OneCardFeedDock.setPosition(target, total);
            MAIN_HANDLER.postDelayed(REFRESH_DOCK, POST_STEP_REFRESH_MS);
            return true;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch step failure", ex);
            return false;
        }
    }

    private static boolean isVisibleZeroHeight(List<?> items, int index) {
        for (Object object : items) {
            LazyListItem item = (LazyListItem) object;
            if (item.patch_getIndex() == index) {
                return item.patch_getSize() <= 0;
            }
        }
        return false;
    }

    @Nullable
    static FeedPosition getCurrentPosition() {
        ActiveFeed feed = findActiveFeed();
        if (feed == null) {
            return null;
        }
        List<?> items = feed.state.patch_getVisibleItems();
        final int total = getTotalItemsCount(feed.state);
        if (items.isEmpty()) {
            return total > 0 ? new FeedPosition(0, total) : null;
        }
        final int top = computeAlignedTopPx(feed, getSafeDensity());
        final int index = findCurrentIndex(items, top);
        if (index < 0) {
            return null;
        }
        lastKnownIndex = index;
        return new FeedPosition(index, total);
    }

    static void scheduleDockRefresh() {
        if (dockRefreshPosted) {
            return;
        }
        dockRefreshPosted = true;
        MAIN_HANDLER.postDelayed(REFRESH_DOCK, DOCK_REFRESH_DEBOUNCE_MS);
    }

    private static void runRefreshDock() {
        dockRefreshPosted = false;
        try {
            if (!isEnabled()) {
                return;
            }
            OneCardFeedDock.updateVisibility();
            FeedPosition position = getCurrentPosition();
            if (position != null) {
                OneCardFeedDock.setPosition(position.index, position.total);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch runRefreshDock failure", ex);
        }
    }

    static void scheduleRealign() {
        MAIN_HANDLER.removeCallbacks(REALIGN_POST);
        MAIN_HANDLER.postDelayed(REALIGN_POST, REALIGN_DELAY_MS);
    }

    private static void runRealignPost() {
        try {
            if (!isEnabled() || isPostDetailShown()) {
                return;
            }
            ActiveFeed feed = findActiveFeed();
            if (feed == null) {
                return;
            }
            final int total = getTotalItemsCount(feed.state);
            final int target = total > 0 ? Math.min(lastKnownIndex, total - 1) : lastKnownIndex;
            if (target < 0) {
                return;
            }
            final int top = computeAlignedTopPx(feed, getSafeDensity());
            suppressScrollDeltaUntilMs = SystemClock.uptimeMillis() + NAV_SCROLL_SUPPRESS_MS;
            scrollDeltaAccumPx = 0f;
            feed.state.patch_requestScrollToItem(target, -top);
            scheduleDockRefresh();
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch runRealignPost failure", ex);
        }
    }

    private static void scheduleTopBarRealign() {
        topBarRealignRetries = 0;
        MAIN_HANDLER.removeCallbacks(REALIGN_IF_MISALIGNED);
        MAIN_HANDLER.postDelayed(REALIGN_IF_MISALIGNED, TOP_BAR_REALIGN_DELAY_MS);
    }

    private static void runRealignIfMisaligned() {
        try {
            if (!isEnabled() || isPostDetailShown()) {
                return;
            }
            final long now = SystemClock.uptimeMillis();
            if (now - lastCardScrollAtMs < TOP_BAR_REALIGN_QUIET_MS) {
                if (topBarRealignRetries < TOP_BAR_REALIGN_MAX_RETRIES) {
                    topBarRealignRetries++;
                    MAIN_HANDLER.postDelayed(REALIGN_IF_MISALIGNED, TOP_BAR_REALIGN_QUIET_MS);
                }
                return;
            }
            ActiveFeed feed = findActiveFeed();
            if (feed == null || !canCollapseTopBarForFeed(feed.state)) {
                return;
            }
            List<?> items = feed.state.patch_getVisibleItems();
            if (items.isEmpty()) {
                return;
            }

            final float density = getSafeDensity();
            final int shownTop = computeShownAlignedTopPx(feed, density);
            final int hiddenTop = Math.min(shownTop,
                    feed.state.patch_getViewportStart() + getHiddenTopOffsetPx());
            final int targetTop = homeTopBarHidden ? hiddenTop : shownTop;
            final int index = findCurrentIndex(items, targetTop);
            LazyListItem item = findVisibleItem(items, index);
            if (item == null) {
                return;
            }

            // Only correct a top-bar-sized mismatch so a paused mid-drag finger is never yanked.
            final int distance = Math.abs(item.patch_getOffset() - targetTop);
            final int minShift = Math.round(TOP_BAR_REALIGN_TOLERANCE_DP * density);
            final int maxShift = Math.max(0, shownTop - hiddenTop)
                    + Math.round(TOP_BAR_REALIGN_EXTRA_SLACK_DP * density);
            if (distance <= minShift || distance > maxShift) {
                return;
            }

            suppressScrollDeltaUntilMs = now + NAV_SCROLL_SUPPRESS_MS;
            scrollDeltaAccumPx = 0f;
            feed.state.patch_requestScrollToItem(index, -targetTop);
            lastKnownIndex = index;
            scheduleDockRefresh();
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch runRealignIfMisaligned failure", ex);
        }
    }

    @Nullable
    private static LazyListItem findVisibleItem(List<?> items, int index) {
        if (index < 0) {
            return null;
        }
        for (Object object : items) {
            LazyListItem item = (LazyListItem) object;
            if (item.patch_getIndex() == index) {
                return item;
            }
        }
        return null;
    }

    // endregion

    // region Compose vertical arrangement and feed bounds callback.

    /**
     * Vertical arrangement matching the Minimal preset's balanced layout:
     * pins sections before the hero (header) to the top, pins sections after the hero
     * (title, caption, action bar) to the bottom, and centers the hero (media, or title+body on
     * text-only posts) in the space between them.
     * <p>
     * Compose's Arrangement.Vertical interface is added to this class during patching.
     */
    public static final class BalancedArrangement {
        private final int heroStart;
        private final int heroEnd;
        private final boolean compact;
        private final OneCardTopComment.CommentPlan commentPlan;

        BalancedArrangement(int heroStart, int heroEnd, boolean compact,
                            OneCardTopComment.CommentPlan commentPlan) {
            this.heroStart = heroStart;
            this.heroEnd = heroEnd;
            this.compact = compact;
            this.commentPlan = commentPlan;
        }

        public void arrange(int totalSize, int[] sizes, int[] outPositions) {
            final float density = getSafeDensity();
            final int bottomGap = Math.round((compact ? 3f : BOTTOM_GROUP_GAP_DP) * density);
            final int heroGap = Math.round((compact ? 2f : HERO_GROUP_GAP_DP) * density);
            final int maxEdgeGap = Math.round((compact
                    ? MAX_STACKED_COMPACT_EDGE_GAP_DP
                    : MAX_STACKED_EDGE_GAP_DP) * density);
            final int maxCommentFooterCushion = Math.round(MAX_COMMENT_FOOTER_CUSHION_DP * density);
            final int oneCardPx = Math.round(commentPlan.oneCardDp() * density);
            final int minOneCardPx = Math.round(commentPlan.minOneCardDp() * density);
            final int twoCardPx = Math.round(commentPlan.twoCardDp() * density);
            final int minTwoCardPx = Math.round(commentPlan.minTwoCardDp() * density);
            arrangeBalanced(totalSize, sizes, outPositions, heroStart, heroEnd,
                    bottomGap, heroGap, maxEdgeGap, maxCommentFooterCushion,
                    oneCardPx, minOneCardPx, twoCardPx, minTwoCardPx);
        }

        static void arrangeBalanced(int totalSize, int[] sizes, int[] outPositions,
                                    int heroStart, int heroEnd, int desiredBottomGap, int desiredHeroGap,
                                    int maxEdgeGapPx, int maxCommentFooterCushionPx,
                                    int oneCardReservePx, int minOneCardReservePx,
                                    int twoCardReservePx, int minTwoCardReservePx) {
            final int count = sizes.length;
            if (count == 0) {
                return;
            }
            if (count == 1) {
                outPositions[0] = Math.max(0, (totalSize - sizes[0]) / 2);
                return;
            }

            int sum = 0;
            for (int size : sizes) {
                sum += size;
            }
            final int extra = totalSize - sum;
            if (extra <= 0) {
                int y = 0;
                for (int i = 0; i < count; i++) {
                    outPositions[i] = y;
                    y += sizes[i];
                }
                return;
            }

            if (heroStart < 0 || heroEnd < heroStart || heroStart >= count) {
                if (count == 2) {
                    outPositions[0] = 0;
                    outPositions[1] = totalSize - sizes[1];
                    return;
                }
                heroStart = 1;
                heroEnd = count - 2;
            } else {
                heroEnd = Math.min(heroEnd, count - 1);
            }

            final int bottomGaps = Math.max(0, countNonZero(sizes, heroEnd + 1, count) - 1);
            final int heroGaps = Math.max(0, countNonZero(sizes, heroStart, heroEnd + 1) - 1);
            final int wantedGapPx = bottomGaps * desiredBottomGap + heroGaps * desiredHeroGap;
            final int bottomGap = wantedGapPx > extra
                    ? (int) ((long) desiredBottomGap * extra / wantedGapPx)
                    : desiredBottomGap;
            final int heroGap = wantedGapPx > extra
                    ? (int) ((long) desiredHeroGap * extra / wantedGapPx)
                    : desiredHeroGap;

            int topHeight = 0;
            for (int i = 0; i < heroStart; i++) {
                topHeight += sizes[i];
            }
            int heroHeight = heroGaps * heroGap;
            for (int i = heroStart; i <= heroEnd; i++) {
                heroHeight += sizes[i];
            }
            int bottomHeight = bottomGaps * bottomGap;
            for (int i = heroEnd + 1; i < count; i++) {
                bottomHeight += sizes[i];
            }

            final int middleSpace = Math.max(0, totalSize - topHeight - bottomHeight);
            final int freeForComment = Math.max(0, middleSpace - heroHeight);
            final int reservedComment = chooseCommentReservePx(
                    freeForComment, oneCardReservePx, minOneCardReservePx,
                    twoCardReservePx, minTwoCardReservePx);
            final int leftover = Math.max(0, middleSpace - heroHeight - reservedComment);

            // Keep header, hero, comments, and Like/Save grouped cohesively on tall screens (like
            // unfolded vertical) instead of stranding header and footer across huge empty voids.
            final int safeMaxEdge = Math.max(0, maxEdgeGapPx);
            final int topEdgeGap = topHeight > 0
                    ? Math.min(safeMaxEdge, bottomHeight > 0 ? leftover / 2 : leftover)
                    : 0;
            final int remainingLeftover = Math.max(0, leftover - topEdgeGap);
            final int bottomEdgeGap;
            if (bottomHeight <= 0) {
                bottomEdgeGap = 0;
            } else if (reservedComment > 0) {
                // reservedComment already includes GAP_ABOVE_DP + GAP_BELOW_DP; keep at most a tiny
                // cushion before the footer so comments and Like/Save stay visually connected.
                bottomEdgeGap = Math.min(Math.max(0, maxCommentFooterCushionPx), remainingLeftover);
            } else {
                bottomEdgeGap = Math.min(safeMaxEdge, remainingLeftover);
            }

            final int totalGroupHeight = topHeight + topEdgeGap + heroHeight
                    + reservedComment + bottomEdgeGap + bottomHeight;
            final int groupStartY = Math.max(0, (totalSize - totalGroupHeight) / 2);

            int y = groupStartY;
            for (int i = 0; i < heroStart; i++) {
                outPositions[i] = y;
                y += sizes[i];
            }

            y += topEdgeGap;
            boolean placedHero = false;
            for (int i = heroStart; i <= heroEnd; i++) {
                if (sizes[i] <= 0) {
                    outPositions[i] = y;
                    continue;
                }
                if (placedHero) {
                    y += heroGap;
                }
                outPositions[i] = y;
                y += sizes[i];
                placedHero = true;
            }

            // Place trailing sections (e.g. Like/Save footer) top-down after the comment band,
            // skipping collapsed 0px sections so they add no dead gaps.
            y += reservedComment + bottomEdgeGap;
            boolean placedBottom = false;
            for (int i = heroEnd + 1; i < count; i++) {
                if (sizes[i] <= 0) {
                    outPositions[i] = y;
                    continue;
                }
                if (placedBottom) {
                    y += bottomGap;
                }
                outPositions[i] = y;
                y += sizes[i];
                placedBottom = true;
            }
        }

        private static int countNonZero(int[] sizes, int from, int to) {
            int nonZero = 0;
            for (int i = from; i < to; i++) {
                if (sizes[i] > 0) {
                    nonZero++;
                }
            }
            return nonZero;
        }

        static int chooseCommentReservePx(int freeForComment,
                                          int oneCardReservePx, int minOneCardReservePx,
                                          int twoCardReservePx, int minTwoCardReservePx) {
            if (twoCardReservePx > 0 && freeForComment >= minTwoCardReservePx) {
                return Math.min(twoCardReservePx, freeForComment);
            }
            if (oneCardReservePx > 0 && freeForComment >= minOneCardReservePx) {
                return Math.min(oneCardReservePx, freeForComment);
            }
            return 0;
        }

        @Override
        public boolean equals(@Nullable Object other) {
            if (this == other) return true;
            if (!(other instanceof BalancedArrangement that)) return false;
            return heroStart == that.heroStart
                    && heroEnd == that.heroEnd
                    && compact == that.compact
                    && commentPlan.equals(that.commentPlan);
        }

        @Override
        public int hashCode() {
            int result = heroStart;
            result = 31 * result + heroEnd;
            result = 31 * result + (compact ? 1 : 0);
            result = 31 * result + commentPlan.hashCode();
            return result;
        }
    }

    private static final class FeedBoundsCallback implements Function1<LayoutCoordinates, Object> {
        private static final FeedBoundsCallback INSTANCE = new FeedBoundsCallback();

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached()
                        || !(coordinates instanceof WindowLayoutCoordinates windowCoords)) {
                    return null;
                }
                final long size = coordinates.patch_getSize();
                final int width = (int) (size >>> 32);
                final int height = (int) size;
                final long origin = windowCoords.patch_localToWindow(0L);
                onFeedBoundsChanged(unpackFirst(origin), unpackSecond(origin), width, height);
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedPatch FeedBoundsCallback failure", ex);
            }
            return null;
        }
    }

    /**
     * Explicit {@link Function1} class (never a lambda, so R8 keeps {@code invoke}) that observes
     * the Home-pager top app bar's window bounds to detect when it has collapsed above the feed.
     */
    private static final class HomeTopBarBoundsCallback implements Function1<LayoutCoordinates, Object> {
        private static final HomeTopBarBoundsCallback INSTANCE = new HomeTopBarBoundsCallback();

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached()
                        || !(coordinates instanceof WindowLayoutCoordinates windowCoords)) {
                    return null;
                }
                final long size = coordinates.patch_getSize();
                final int width = (int) (size >>> 32);
                final int height = (int) size;
                final long origin = windowCoords.patch_localToWindow(0L);
                onHomeTopBarBoundsChanged(coordinates, unpackFirst(origin), unpackSecond(origin), width, height);
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedPatch HomeTopBarBoundsCallback failure", ex);
            }
            return null;
        }
    }

    // endregion
}
