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

    /**
     * Rich non-media sections (link preview card, crosspost, poll, gallery with footer) that
     * shrink to fit inside the page without forcing a single image aspect ratio.
     */
    public interface FlexSection {
    }

    // endregion

    // region Layout constants (matching the Minimal preset).

    static final float HERO_CORNER_DP = 20f;
    static final float SIDE_MARGIN_DP = 16f;
    static final float DOCK_HEIGHT_DP = 44f;
    static final float DOCK_HEIGHT_COMPACT_DP = 36f;
    static final float COMPACT_WINDOW_HEIGHT_DP = 480f;
    static final int CAPTION_MAX_LINES = 2;

    private static final float MIN_PAGE_HEIGHT_DP = 160f;
    private static final float COMPACT_PAGE_HEIGHT_DP = 360f;
    private static final float TIGHT_PAGE_HEIGHT_DP = 260f;
    private static final float FALLBACK_TOP_BAR_DP = 56f;
    private static final float MIN_FEED_HEIGHT_FRACTION = 0.4f;
    private static final float METRIC_CHANGE_EPSILON_DP = 1f;

    private static final float MIN_ASPECT_RATIO = 0.2f;
    private static final float MAX_ASPECT_RATIO = 5f;

    private static final float COLUMN_TOP_PAD_DP = 6f;
    private static final float COLUMN_BOTTOM_PAD_DP = 4f;
    private static final float COLUMN_COMPACT_PAD_DP = 2f;
    private static final float MEDIA_VERTICAL_PAD_DP = 8f;
    private static final float MEDIA_COMPACT_VERTICAL_PAD_DP = 4f;
    private static final float TEXT_CARD_INNER_SIDE_PAD_DP = 12f;
    private static final float TEXT_CARD_INNER_VERTICAL_PAD_DP = 14f;
    private static final float TEXT_CARD_OUTER_GAP_DP = 6f;
    private static final float BOTTOM_GROUP_GAP_DP = 4f;
    private static final float HERO_GROUP_GAP_DP = 4f;

    private static final long RAPID_STEP_WINDOW_MS = 180L;
    private static final long POST_STEP_REFRESH_MS = 100L;
    private static final long DOCK_REFRESH_DEBOUNCE_MS = 40L;
    private static final long REALIGN_DELAY_MS = 150L;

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
    private static final Map<Object, Boolean> oneCardListStates =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, PostLayoutInfo> postLayouts = new WeakHashMap<>();
    private static final Map<Object, Boolean> textSectionHasMedia = new WeakHashMap<>();

    @Nullable
    private static Object heroShape;
    @Nullable
    private static Object rectShape;
    @Nullable
    private static MutableState layoutTickState;
    private static int layoutTick;
    private static boolean layoutBumpPosted;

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
    private static float lastContentOffsetTopDp = -1f;
    private static PageMetrics cachedMetrics = new PageMetrics(560f, 120f, false, false);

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
     * Injection point.
     */
    public static void onMainActivityResumed(Activity activity) {
        if (!isEnabled()) {
            return;
        }
        try {
            OneCardFeedDock.onMainActivityResumed(activity);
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
        final boolean compact;
        final boolean tight;

        PageMetrics(float pageHeightDp, float bottomReserveDp, boolean compact, boolean tight) {
            this.pageHeightDp = pageHeightDp;
            this.bottomReserveDp = bottomReserveDp;
            this.compact = compact;
            this.tight = tight;
        }
    }

    static void onWindowMetricsChanged(int winWidthPx, int winHeightPx,
                                       int sysTopPx, int sysBottomPx,
                                       int dockTopPx, boolean sizeChanged) {
        windowWidthPx = winWidthPx;
        windowHeightPx = winHeightPx;
        systemTopPx = sysTopPx;
        systemBottomPx = sysBottomPx;
        dockTopInWindowPx = dockTopPx;
        if (sizeChanged) {
            // Reset stale feed bounds until the rotated/folded LazyColumn reports its new size.
            feedWidthPx = 0;
            feedHeightPx = 0;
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
    }

    private static PageMetrics getPageMetrics() {
        recomputePageMetrics(false);
        return cachedMetrics;
    }

    private static void recomputePageMetrics(boolean notifyIfChanged) {
        final float density = getSafeDensity();
        final int winH = windowHeightPx > 0
                ? windowHeightPx
                : Resources.getSystem().getDisplayMetrics().heightPixels;
        if (winH <= 0) {
            return;
        }

        final float feedTop = feedHeightPx > 0 ? feedTopInWindowPx : 0f;
        final float feedHeight = feedHeightPx > 0 ? feedHeightPx : winH;
        final float topOffsetPx = resolveTopOffsetPx(feedTop, density);

        final float dockTop;
        if (dockTopInWindowPx > 0) {
            dockTop = dockTopInWindowPx;
        } else {
            final float dockDp = getDockHeightDp(winH / density);
            final float navDp = GlassNavigationBarPatch.getBottomBarClearanceDp();
            dockTop = winH - systemBottomPx - (navDp + dockDp) * density;
        }

        PageMetrics next = computePageMetrics(feedTop, feedHeight, topOffsetPx, dockTop, density);
        final boolean changed = Math.abs(next.pageHeightDp - cachedMetrics.pageHeightDp) >= METRIC_CHANGE_EPSILON_DP
                || Math.abs(next.bottomReserveDp - cachedMetrics.bottomReserveDp) >= METRIC_CHANGE_EPSILON_DP;
        if (changed) {
            cachedMetrics = next;
            if (notifyIfChanged) {
                postLayoutBump();
            }
        }
    }

    /**
     * Computes the exact visible post height and the pure-black bottom reserve that sits behind
     * the Prev/Next dock and bottom navigation bar so the next post never peeks in.
     */
    static PageMetrics computePageMetrics(float feedTopPx, float feedHeightPx,
                                          float topOffsetPx, float dockTopPx, float density) {
        final float safeDensity = density > 0f ? density : 1f;
        final float feedBottomPx = feedTopPx + Math.max(0f, feedHeightPx);
        final float visibleTopPx = feedTopPx + Math.max(0f, topOffsetPx);
        final float usableBottomPx = Math.min(feedBottomPx, dockTopPx);

        final float rawPageDp = (usableBottomPx - visibleTopPx) / safeDensity;
        final float pageHeightDp = Math.max(MIN_PAGE_HEIGHT_DP, rawPageDp);
        final float bottomReserveDp = Math.max(0f, (feedBottomPx - usableBottomPx) / safeDensity);
        return new PageMetrics(
                pageHeightDp,
                bottomReserveDp,
                pageHeightDp < COMPACT_PAGE_HEIGHT_DP,
                pageHeightDp < TIGHT_PAGE_HEIGHT_DP
        );
    }

    private static float resolveTopOffsetPx(float feedTopPx, float density) {
        ActiveFeed active = findActiveFeed();
        if (active != null) {
            if (active.contentOffsetTopDp >= 0f) {
                lastContentOffsetTopDp = active.contentOffsetTopDp;
            }
            final int viewportStart = active.state.patch_getViewportStart();
            final float fromPadding = Math.max(0, -viewportStart);
            final float fromOffset = active.contentOffsetTopDp > 0f
                    ? active.contentOffsetTopDp * density
                    : 0f;
            final float resolved = Math.max(fromPadding, fromOffset);
            if (resolved > 0f || active.contentOffsetTopDp == 0f) {
                return resolved;
            }
        }
        if (lastContentOffsetTopDp >= 0f) {
            return lastContentOffsetTopDp * density;
        }
        // Before the feed reports its offset, reserve the status bar and top app bar when edge-to-edge.
        if (feedTopPx <= systemTopPx + 4f * density) {
            return Math.max(0f, systemTopPx - feedTopPx) + FALLBACK_TOP_BAR_DP * density;
        }
        return 0f;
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

            PostLayoutInfo info = analyzePost(sections);
            postLayouts.put(postSection, info);
            lastPostRef = postSection;
            lastPostInfo = info;

            final Boolean hasVisual = info.hasMedia || info.hasFlex;
            for (int i = 0; i < sections.size(); i++) {
                Object section = sections.get(i);
                if (section instanceof TitleSection || section instanceof BodyTextSection) {
                    textSectionHasMedia.put(section, hasVisual);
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
            final float topPad = metrics.compact ? COLUMN_COMPACT_PAD_DP : COLUMN_TOP_PAD_DP;
            final float bottomPad = metrics.compact ? COLUMN_COMPACT_PAD_DP : COLUMN_BOTTOM_PAD_DP;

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
            return new BalancedArrangement(info.heroStart, info.heroEnd, getPageMetrics().compact);
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getColumnArrangement failure", ex);
            return arrangement;
        }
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
            if (section instanceof MediaSection) {
                return buildMediaBoxModifier(modifier, section, metrics);
            }
            if (section instanceof FlexSection) {
                return buildFlexBoxModifier(modifier, metrics);
            }
            if (info.isTextOnly() && isTextHeroSection(section)) {
                return buildTextHeroBoxModifier(modifier, section, info, metrics);
            }
            if (section instanceof TitleSection) {
                final float topPad = metrics.compact ? 2f : 4f;
                Object result = ((OneCardModifier) modifier).patch_fillMaxWidth();
                return ((Modifier) result).patch_padding(0f, topPad, 0f, 0f);
            }
            if (section instanceof BodyTextSection) {
                return ((OneCardModifier) modifier).patch_fillMaxWidth();
            }
            return modifier;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch getSectionBoxModifier failure", ex);
            return modifier;
        }
    }

    private static Object buildMediaBoxModifier(Object modifier, Object section, PageMetrics metrics) {
        final float verticalPad = metrics.compact ? MEDIA_COMPACT_VERTICAL_PAD_DP : MEDIA_VERTICAL_PAD_DP;
        Object result = applyWeight(modifier, 1f, false);
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        result = ((Modifier) result).patch_padding(SIDE_MARGIN_DP, verticalPad, SIDE_MARGIN_DP, verticalPad);
        // Reset min constraints to 0 and center the photo so aspectRatio can shrink width for tall
        // images in landscape and shrink height for wide images in portrait.
        result = ((OneCardModifier) result).patch_wrapContentCenter();

        final float aspectRatio = getMediaAspectRatio(section);
        if (aspectRatio > 0f) {
            result = ((OneCardModifier) result).patch_aspectRatio(aspectRatio);
        }

        result = AmbientCardLight.trackOneCardHero(result, true);
        Object shape = getHeroShape();
        return shape != null ? ((Modifier) result).patch_clip(shape) : result;
    }

    private static Object buildFlexBoxModifier(Object modifier, PageMetrics metrics) {
        final float verticalPad = metrics.compact ? MEDIA_COMPACT_VERTICAL_PAD_DP : MEDIA_VERTICAL_PAD_DP;
        Object result = applyWeight(modifier, 1f, false);
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        result = ((Modifier) result).patch_padding(0f, verticalPad, 0f, verticalPad);
        Object shape = getRectShape();
        return shape != null ? ((Modifier) result).patch_clip(shape) : result;
    }

    private static Object buildTextHeroBoxModifier(Object modifier, Object section,
                                                   PostLayoutInfo info, PageMetrics metrics) {
        final boolean isFirst = section == info.firstTextSection;
        final boolean isLast = section == info.lastTextSection;
        final float outerGap = metrics.compact ? 2f : TEXT_CARD_OUTER_GAP_DP;
        final float innerVPad = metrics.compact ? 8f : TEXT_CARD_INNER_VERTICAL_PAD_DP;

        Object result = section instanceof BodyTextSection
                ? applyWeight(modifier, 1f, false)
                : modifier;
        result = ((OneCardModifier) result).patch_fillMaxWidth();
        if (isFirst || isLast) {
            result = ((Modifier) result).patch_padding(0f, isFirst ? outerGap : 0f, 0f, isLast ? outerGap : 0f);
        }
        // Track outside the inner padding so the rounded text card rim wraps the padded box
        // while Column guarantees it never overlaps the header or action bar.
        result = AmbientCardLight.trackOneCardHero(result, false);
        result = ((Modifier) result).patch_padding(
                TEXT_CARD_INNER_SIDE_PAD_DP,
                isFirst ? innerVPad : 0f,
                TEXT_CARD_INNER_SIDE_PAD_DP,
                isLast ? innerVPad : 0f
        );
        if (section instanceof BodyTextSection) {
            Object shape = getRectShape();
            if (shape != null) {
                result = ((Modifier) result).patch_clip(shape);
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
            if (original.get(i) instanceof MediaSection) {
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
            Object section = original.get(i);
            if (section instanceof TitleSection) {
                titles.add(section);
            } else if (section instanceof FlairSection) {
                flairs.add(section);
            } else {
                others.add(section);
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

    private static boolean isTextHeroSection(Object section) {
        return section instanceof TitleSection
                || section instanceof FlairSection
                || section instanceof BodyTextSection;
    }

    private static PostLayoutInfo analyzePost(List<Object> sections) {
        int firstVisual = -1;
        int lastVisual = -1;
        int firstText = -1;
        int lastText = -1;
        boolean hasMedia = false;
        boolean hasFlex = false;

        for (int i = 0; i < sections.size(); i++) {
            Object section = sections.get(i);
            if (section instanceof MediaSection) {
                hasMedia = true;
                if (firstVisual < 0) firstVisual = i;
                lastVisual = i;
            } else if (section instanceof FlexSection) {
                hasFlex = true;
                if (firstVisual < 0) firstVisual = i;
                lastVisual = i;
            } else if (isTextHeroSection(section)) {
                if (firstText < 0) firstText = i;
                lastText = i;
            }
        }

        final int heroStart;
        final int heroEnd;
        if (firstVisual >= 0) {
            heroStart = firstVisual;
            heroEnd = lastVisual;
        } else if (firstText >= 0) {
            heroStart = firstText;
            heroEnd = lastText;
        } else {
            heroStart = -1;
            heroEnd = -1;
        }

        Object firstTextObj = firstText >= 0 ? sections.get(firstText) : null;
        Object lastTextObj = lastText >= 0 ? sections.get(lastText) : null;
        return new PostLayoutInfo(hasMedia, hasFlex, heroStart, heroEnd, firstTextObj, lastTextObj);
    }

    private static final class PostLayoutInfo {
        final boolean hasMedia;
        final boolean hasFlex;
        final int heroStart;
        final int heroEnd;
        @Nullable
        final Object firstTextSection;
        @Nullable
        final Object lastTextSection;

        PostLayoutInfo(boolean hasMedia, boolean hasFlex, int heroStart, int heroEnd,
                       @Nullable Object firstTextSection, @Nullable Object lastTextSection) {
            this.hasMedia = hasMedia;
            this.hasFlex = hasFlex;
            this.heroStart = heroStart;
            this.heroEnd = heroEnd;
            this.firstTextSection = firstTextSection;
            this.lastTextSection = lastTextSection;
        }

        boolean isTextOnly() {
            return !hasMedia && !hasFlex && firstTextSection != null;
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
            PageMetrics metrics = getPageMetrics();
            final int cap = hasVisual
                    ? (metrics.tight ? 1 : (metrics.compact ? 2 : 3))
                    : (metrics.tight ? 2 : (metrics.compact ? 3 : 5));
            return original > 0 ? Math.min(original, cap) : cap;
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
            PageMetrics metrics = getPageMetrics();
            final int cap = hasVisual
                    ? (metrics.tight ? 1 : CAPTION_MAX_LINES)
                    : (metrics.tight ? 3 : (metrics.compact ? 5 : 10));
            return original > 0 ? Math.min(original, cap) : cap;
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch capSelectedPreviewMaxLines failure", ex);
            return original;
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

    private static int computeAlignedTopPx(ActiveFeed feed, float density) {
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

            feed.state.patch_requestScrollToItem(target, -top);
            lastSteppedStateRef = new WeakReference<>(feed.state);
            lastSteppedIndex = target;
            lastSteppedAtMs = now;
            lastKnownIndex = target;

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
            feed.state.patch_requestScrollToItem(target, -top);
            scheduleDockRefresh();
        } catch (Exception ex) {
            Logger.printException(() -> "OneCardFeedPatch runRealignPost failure", ex);
        }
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

        BalancedArrangement(int heroStart, int heroEnd, boolean compact) {
            this.heroStart = heroStart;
            this.heroEnd = heroEnd;
            this.compact = compact;
        }

        public void arrange(int totalSize, int[] sizes, int[] outPositions) {
            final float density = getSafeDensity();
            final int bottomGap = Math.round((compact ? 2f : BOTTOM_GROUP_GAP_DP) * density);
            final int heroGap = Math.round((compact ? 2f : HERO_GROUP_GAP_DP) * density);
            arrangeBalanced(totalSize, sizes, outPositions, heroStart, heroEnd, bottomGap, heroGap);
        }

        static void arrangeBalanced(int totalSize, int[] sizes, int[] outPositions,
                                    int heroStart, int heroEnd, int desiredBottomGap, int desiredHeroGap) {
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

            // Pin leading sections (header) to the top.
            int topEnd = 0;
            for (int i = 0; i < heroStart; i++) {
                outPositions[i] = topEnd;
                topEnd += sizes[i];
            }

            final int bottomCount = count - 1 - heroEnd;
            final int bottomGaps = Math.max(0, bottomCount - 1);
            final int heroGaps = Math.max(0, heroEnd - heroStart);
            final int wantedGapPx = bottomGaps * desiredBottomGap + heroGaps * desiredHeroGap;
            final int bottomGap = wantedGapPx > extra
                    ? (int) ((long) desiredBottomGap * extra / wantedGapPx)
                    : desiredBottomGap;
            final int heroGap = wantedGapPx > extra
                    ? (int) ((long) desiredHeroGap * extra / wantedGapPx)
                    : desiredHeroGap;

            // Pin trailing sections (title, caption, action bar) to the bottom.
            int bottomStart = totalSize;
            for (int i = count - 1; i > heroEnd; i--) {
                bottomStart -= sizes[i];
                outPositions[i] = bottomStart;
                if (i > heroEnd + 1) {
                    bottomStart -= bottomGap;
                }
            }

            // Center the hero group in the remaining vertical space.
            int heroHeight = heroGaps * heroGap;
            for (int i = heroStart; i <= heroEnd; i++) {
                heroHeight += sizes[i];
            }
            int heroY = topEnd + Math.max(0, (bottomStart - topEnd - heroHeight) / 2);
            for (int i = heroStart; i <= heroEnd; i++) {
                outPositions[i] = heroY;
                heroY += sizes[i] + heroGap;
            }
        }

        @Override
        public boolean equals(@Nullable Object other) {
            if (this == other) return true;
            if (!(other instanceof BalancedArrangement that)) return false;
            return heroStart == that.heroStart && heroEnd == that.heroEnd && compact == that.compact;
        }

        @Override
        public int hashCode() {
            int result = heroStart;
            result = 31 * result + heroEnd;
            result = 31 * result + (compact ? 1 : 0);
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

    // endregion
}
