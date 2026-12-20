/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 *
 * Sampling, edge-ring blur, fade, and 9-patch glow algorithm adapted from HushGram
 * (https://github.com/SysAdminDoc/HushGram, AmbientLight.java and ReelBlurBars.java, GPL-3.0).
 */

package app.morphe.extension.reddit.patches;

import static app.morphe.extension.reddit.utils.ComposeUtils.unpackFirst;
import static app.morphe.extension.reddit.utils.ComposeUtils.unpackSecond;

import android.app.Activity;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.WindowInsetsCompat;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.AmbientArea;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.AmbientSpeed;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.CardModifier;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.LayoutCoordinates;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.StackedCard;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.WindowLayoutCoordinates;
import app.morphe.extension.reddit.settings.Settings;
import app.morphe.extension.reddit.utils.ComposeUtils;
import app.morphe.extension.reddit.utils.ComposeUtils.ContentDrawScope;
import app.morphe.extension.reddit.utils.ComposeUtils.Modifier;
import app.morphe.extension.reddit.utils.ComposeUtils.MutableState;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.settings.preference.SeekBarPreference;
import kotlin.jvm.functions.Function1;

/**
 * Draws a soft, fading ambient glow around rounded feed post cards, and optionally inside
 * each card behind its header and action bar.
 * <p>
 * Each visible card is sampled into a tiny 16x16 bitmap (from its primary photo, video,
 * gallery, or thumbnail when present, or from the card itself for text-only posts). Its edge
 * colors are stretched into an 8-cell border, box-blurred, and faded smoothly as colors
 * change. Still posts back off their polling interval to save battery; videos keep polling at
 * the chosen speed.
 * <p>
 * All methods run on the main thread. Function1 implementations are explicit classes created
 * lazily, never lambdas and never during class initialization.
 */
final class AmbientCardLight {

    // region Constants.

    /**
     * Maximum number of visible cards sampled per tick (covers multi-column unfolded feeds).
     */
    private static final int MAX_LIGHTS = 8;

    /**
     * Each sampled copy is SAMPLE pixels square; the glow bitmap adds RING cells on every side.
     */
    private static final int SAMPLE = 16;
    private static final int RING = 8;
    private static final int SIDE = SAMPLE + 2 * RING;
    private static final int[] NINE_PATCH_CELLS = {0, RING, RING + SAMPLE, SIDE};

    /**
     * Per-channel threshold below which a pixel counts as a black letterbox bar.
     */
    private static final int BLACK_THRESHOLD = 16;

    /**
     * Average per-channel change required before a new sample triggers a cross-fade.
     */
    private static final int CHANGE_THRESHOLD = 6;

    /**
     * Consecutive unchanged samples before a still card starts doubling its rest interval.
     */
    private static final int STEADY_SAMPLES = 3;
    private static final long LONGEST_REST_MS = 4000L;
    private static final long FADE_FRAME_MS = 16L;
    private static final long INITIAL_SAMPLE_DELAY_MS = 40L;
    private static final long UNLIT_MAX_REST_MS = 1000L;

    private static final int MIN_SAMPLE_PX = 16;
    private static final float MIN_MEDIA_DP = 40f;
    private static final float MIN_RESAMPLE_VISIBLE_FRACTION = 0.25f;
    private static final float MAX_VIDEO_OVERSIZE = 1.25f;
    private static final int MAX_ANCESTOR_DEPTH = 32;
    private static final int MAX_VIEW_WALK = 256;
    private static final float MIN_POSITION_DELTA_PX = 0.5f;
    private static final float STAGE_ORIGIN_TOLERANCE_PX = 2f;

    /**
     * Relative alpha multipliers applied on top of the user's Glow intensity setting.
     * Inner media glow stays slightly softer so white titles and icons remain easy to read.
     * Text-only cards stay subtle so AMOLED gaps do not turn into a flat grey band.
     */
    private static final float INNER_MEDIA_ALPHA_SCALE = 0.75f;
    private static final float TEXT_OUTER_ALPHA_SCALE = 0.55f;
    private static final float TEXT_INNER_ALPHA_SCALE = 0.28f;
    private static final float TEXT_INNER_MAX_DP = 36f;
    private static final float MEDIA_CORNER_DP = 16f;

    /**
     * Gentle luminance floor for text-only cards in dark mode, lifted equally across RGB so
     * any color tint from a subreddit icon or flair is preserved.
     */
    private static final int TEXT_CARD_MIN_LUMA = 80;

    private static final int TICK_MASK = 0x3FFFFFFF;

    private static final String[] MEDIA_TAG_SUFFIXES = {
            "_self_image",
            "_media_video",
            "_media_gif",
            "_image_gallery",
            "_content_link_image",
            "_link_thumbnail",
            "_thumbnail"
    };
    private static final String LEGACY_IMAGE_TAG = "post_image";

    // endregion

    // region Shared main-thread state.

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final Map<LayoutCoordinates, CardLight> cards = new IdentityHashMap<>();
    private static final Map<LayoutCoordinates, FeedStage> stages = new IdentityHashMap<>();

    private static final Paint GLOW_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final Rect SRC_RECT = new Rect();
    private static final RectF DST_RECT = new RectF();
    private static final RectF SCRATCH_CARD_RECT = new RectF();
    private static final RectF SCRATCH_MEDIA_RECT = new RectF();
    private static final Rect SCRATCH_WINDOW_RECT = new Rect();
    private static final Rect SCRATCH_STAGE_RECT = new Rect();
    private static final Rect SCRATCH_OTHER_STAGE_RECT = new Rect();
    private static final Rect SCRATCH_VIEW_RECT = new Rect();
    private static final int[] SCRATCH_LOCATION = new int[2];
    private static final float[] PATCH_X = new float[4];
    private static final float[] PATCH_Y = new float[4];
    private static final int[] RING_ALPHA = buildRingAlphaTable();

    private static final Runnable SAMPLE_TICK = AmbientCardLight::runSampleTick;
    private static final Runnable FADE_TICK = AmbientCardLight::runFadeTick;
    private static final Runnable PRUNE_TICK = AmbientCardLight::runPruneTick;
    private static final Runnable POSTED_DRAW_BUMP = AmbientCardLight::runPostedDrawBump;

    @Nullable
    private static WeakReference<Activity> mainActivityRef;
    private static boolean lifecycleRegistered;
    private static boolean isMainResumed;

    private static boolean sampleScheduled;
    private static long nextSampleAtMs;
    private static boolean fadeScheduled;
    private static boolean pruneScheduled;
    private static boolean drawBumpPosted;

    @Nullable
    private static MutableState drawTickState;
    @Nullable
    private static MutableState scrollTickState;
    private static long drawTick;
    private static int scrollTick;
    private static boolean scrollDirtyThisFrame;
    private static long stageDrawCounter;

    // endregion

    private AmbientCardLight() {
    }

    // region Entry points called by RoundedPostCardsPatch.

    static void onMainActivityResumed(Activity activity) {
        registerLifecycleIfNeeded(activity);
        mainActivityRef = new WeakReference<>(activity);
        isMainResumed = true;
        scrollDirtyThisFrame = false;
        // Redraw right away so changes made in settings apply without restarting.
        postDrawBump();
        wakeSampler(INITIAL_SAMPLE_DELAY_MS);
        scheduleFadeIfNeeded();
    }

    /**
     * Attaches position tracking and outer-glow drawing to a feed list or staggered grid.
     */
    static Object attachFeed(Object modifier) {
        ensureStates();
        FeedHandle handle = new FeedHandle();
        Object result = ((CardModifier) modifier).patch_onGloballyPositioned(new FeedPositionCallback(handle));
        return ((Modifier) result).patch_drawWithContent(new FeedStageDraw(handle));
    }

    /**
     * Attaches position tracking and inner-glow drawing inside a card's rounded clip.
     */
    static Object attachCard(Object modifier, @Nullable StackedCard stackedCard) {
        ensureStates();
        CardHandle handle = new CardHandle(stackedCard);
        Object result = ((CardModifier) modifier).patch_onGloballyPositioned(new CardPositionCallback(handle));
        return ((Modifier) result).patch_drawWithContent(new CardInnerDraw(handle));
    }

    /**
     * Attaches a shared position listener to modifiers carrying a known feed media test tag.
     */
    static Object trackMediaIfTagged(Object modifier, String tag) {
        if (!isMediaTag(tag)) {
            return modifier;
        }
        return ((CardModifier) modifier).patch_onGloballyPositioned(MediaPositionCallback.INSTANCE);
    }

    private static boolean isMediaTag(String tag) {
        if (LEGACY_IMAGE_TAG.equals(tag)) {
            return true;
        }
        for (String suffix : MEDIA_TAG_SUFFIXES) {
            if (tag.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    // endregion

    // region Lifecycle and scheduling.

    private static void registerLifecycleIfNeeded(Activity activity) {
        if (lifecycleRegistered) {
            return;
        }
        Application application = activity.getApplication();
        if (application == null) {
            return;
        }
        lifecycleRegistered = true;
        application.registerActivityLifecycleCallbacks(new LifecycleTracker());
    }

    private static void onMainActivityPaused(Activity activity) {
        if (getMainActivity() != activity) {
            return;
        }
        isMainResumed = false;
        stopTimers();
    }

    private static void onMainActivityDestroyed(Activity activity) {
        if (getMainActivity() != activity) {
            return;
        }
        isMainResumed = false;
        mainActivityRef = null;
        stopTimers();
        cards.clear();
        stages.clear();
    }

    @Nullable
    private static Activity getMainActivity() {
        return mainActivityRef == null ? null : mainActivityRef.get();
    }

    private static void stopTimers() {
        MAIN_HANDLER.removeCallbacks(SAMPLE_TICK);
        MAIN_HANDLER.removeCallbacks(FADE_TICK);
        MAIN_HANDLER.removeCallbacks(PRUNE_TICK);
        sampleScheduled = false;
        fadeScheduled = false;
        pruneScheduled = false;
    }

    private static void wakeSampler(long delayMs) {
        if (!isMainResumed || cards.isEmpty()) {
            return;
        }
        final long targetMs = SystemClock.uptimeMillis() + Math.max(0L, delayMs);
        if (sampleScheduled && nextSampleAtMs <= targetMs) {
            return;
        }
        if (sampleScheduled) {
            MAIN_HANDLER.removeCallbacks(SAMPLE_TICK);
        }
        sampleScheduled = true;
        nextSampleAtMs = targetMs;
        MAIN_HANDLER.postAtTime(SAMPLE_TICK, targetMs);
    }

    private static void scheduleFadeIfNeeded() {
        if (fadeScheduled || !isMainResumed || !hasFadingCard()) {
            return;
        }
        fadeScheduled = true;
        MAIN_HANDLER.postDelayed(FADE_TICK, FADE_FRAME_MS);
    }

    private static boolean hasFadingCard() {
        for (CardLight light : cards.values()) {
            if (light.fading) {
                return true;
            }
        }
        return false;
    }

    private static void schedulePrune() {
        if (pruneScheduled || !isMainResumed) {
            return;
        }
        pruneScheduled = true;
        MAIN_HANDLER.post(PRUNE_TICK);
    }

    private static void ensureStates() {
        if (drawTickState == null) {
            drawTickState = (MutableState) ComposeUtils.newMutableState((int) (drawTick & TICK_MASK));
        }
        if (scrollTickState == null) {
            scrollTickState = (MutableState) ComposeUtils.newMutableState(scrollTick);
        }
    }

    private static void readDrawTick() {
        if (drawTickState != null) {
            drawTickState.patch_getValue();
        }
    }

    private static void readScrollTick() {
        if (scrollTickState != null) {
            scrollTickState.patch_getValue();
        }
    }

    private static void bumpDrawTick() {
        drawTick++;
        scrollDirtyThisFrame = false;
        if (drawTickState != null) {
            drawTickState.patch_setValue((int) (drawTick & TICK_MASK));
        }
    }

    private static void postDrawBump() {
        if (drawBumpPosted) {
            return;
        }
        drawBumpPosted = true;
        MAIN_HANDLER.post(POSTED_DRAW_BUMP);
    }

    private static void runPostedDrawBump() {
        drawBumpPosted = false;
        try {
            bumpDrawTick();
        } catch (Exception ex) {
            Logger.printException(() -> "AmbientCardLight draw bump failure", ex);
        }
    }

    /**
     * Invalidates only the feed's outer-glow draw phase when a card moves, at most once per frame.
     * Called from onGloballyPositioned, outside composition and draw snapshots.
     */
    private static void markScrollDirty() {
        if (scrollDirtyThisFrame || !Settings.FEED_CARDS_AMBIENT_AREA.get().includesOutside()) {
            return;
        }
        scrollDirtyThisFrame = true;
        scrollTick = (scrollTick + 1) & TICK_MASK;
        if (scrollTickState == null) {
            return;
        }
        try {
            scrollTickState.patch_setValue(scrollTick);
        } catch (Exception ex) {
            postDrawBump();
        }
    }

    private static void runFadeTick() {
        fadeScheduled = false;
        if (!isMainResumed) {
            return;
        }
        try {
            final long now = SystemClock.uptimeMillis();
            boolean anyUpdated = false;
            boolean stillFading = false;
            for (CardLight light : cards.values()) {
                if (!light.fading) {
                    continue;
                }
                anyUpdated = true;
                stillFading |= light.blend(now);
            }
            if (anyUpdated) {
                bumpDrawTick();
            }
            if (stillFading) {
                fadeScheduled = true;
                MAIN_HANDLER.postDelayed(FADE_TICK, FADE_FRAME_MS);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "AmbientCardLight fade tick failure", ex);
        }
    }

    /**
     * Drops cards that were detached or deactivated into a LazyColumn reuse pool (still attached,
     * but skipped by the latest draw pass) so they never leave a ghost glow behind.
     */
    private static void runPruneTick() {
        pruneScheduled = false;
        try {
            if (pruneStaleEntries()) {
                markScrollDirty();
            }
        } catch (Exception ex) {
            Logger.printException(() -> "AmbientCardLight prune failure", ex);
        }
    }

    private static boolean pruneStaleEntries() {
        boolean removedLitCard = false;

        Iterator<FeedStage> stageIterator = stages.values().iterator();
        while (stageIterator.hasNext()) {
            FeedStage stage = stageIterator.next();
            if (!stage.coordinates.patch_isAttached()) {
                stageIterator.remove();
            }
        }

        Iterator<CardLight> cardIterator = cards.values().iterator();
        while (cardIterator.hasNext()) {
            CardLight light = cardIterator.next();
            if (!light.coordinates.patch_isAttached() || isDeactivatedInStage(light)) {
                if (light.face != null) {
                    removedLitCard = true;
                }
                cardIterator.remove();
                continue;
            }
            light.pruneDetachedMedia();
        }
        return removedLitCard;
    }

    private static boolean isDeactivatedInStage(CardLight light) {
        FeedStage stage = light.stage;
        if (stage == null || !stage.coordinates.patch_isAttached()) {
            return false;
        }
        if (stage.lastVerifiedTick < 0L) {
            return false;
        }
        // A placed card always redraws when drawTick advances. Falling behind a verified tick
        // while receiving no newer position callback means LazyColumn deactivated it.
        return light.lastDrawTick < stage.lastVerifiedTick
                && light.lastPositionMs < stage.lastVerifiedMs
                && light.createdAtMs < stage.lastVerifiedMs;
    }

    // endregion

    // region Sampling.

    private static void runSampleTick() {
        sampleScheduled = false;
        if (!isMainResumed) {
            return;
        }

        try {
            if (pruneStaleEntries()) {
                bumpDrawTick();
            }
            if (cards.isEmpty()) {
                return;
            }

            AmbientSpeed speed = Settings.FEED_CARDS_AMBIENT_SPEED.get();
            Activity activity = getMainActivity();
            Window window = getSampleableWindow(activity);
            if (window == null) {
                wakeSampler(speed.sampleMillis);
                return;
            }

            View decorView = window.getDecorView();
            computeVisibleWindowRect(decorView, SCRATCH_WINDOW_RECT);
            if (SCRATCH_WINDOW_RECT.isEmpty()) {
                wakeSampler(speed.sampleMillis);
                return;
            }

            final long now = SystemClock.uptimeMillis();
            List<View> videoViews = collectVisibleVideoViews(decorView);
            long nextDelay = LONGEST_REST_MS;
            int sampled = 0;

            for (CardLight light : new ArrayList<>(cards.values())) {
                if (sampled >= MAX_LIGHTS) {
                    break;
                }
                final long wait = sampleCard(window, light, videoViews, speed, now);
                if (wait >= 0L) {
                    sampled++;
                    nextDelay = Math.min(nextDelay, wait);
                }
            }

            if (sampled == 0) {
                nextDelay = speed.sampleMillis;
            }
            wakeSampler(Math.max(speed.sampleMillis, Math.min(nextDelay, LONGEST_REST_MS)));
        } catch (Exception ex) {
            Logger.printException(() -> "AmbientCardLight sample tick failure", ex);
        }
    }

    @Nullable
    private static Window getSampleableWindow(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return null;
        }
        View decorView = window.peekDecorView();
        if (decorView == null || !decorView.isShown()
                || decorView.getWindowVisibility() != View.VISIBLE
                || !decorView.hasWindowFocus()) {
            return null;
        }
        return window;
    }

    private static void computeVisibleWindowRect(View decorView, Rect out) {
        out.set(0, 0, decorView.getWidth(), decorView.getHeight());
        WindowInsets rawInsets = decorView.getRootWindowInsets();
        if (rawInsets != null) {
            Insets bars = WindowInsetsCompat.toWindowInsetsCompat(rawInsets, decorView)
                    .getInsets(WindowInsetsCompat.Type.systemBars());
            out.left += bars.left;
            out.top += bars.top;
            out.right -= bars.right;
            out.bottom -= bars.bottom;
        }
        if (out.left >= out.right || out.top >= out.bottom) {
            out.setEmpty();
        }
    }

    /**
     * Samples one visible card if due.
     *
     * @return Suggested delay until this card should be checked again, or -1 if not visible.
     */
    private static long sampleCard(Window window, CardLight light, List<View> videoViews,
                                   AmbientSpeed speed, long now) {
        if (!light.coordinates.patch_isAttached() || light.isHiddenOrStacked()) {
            return -1L;
        }

        FeedStage stage = resolveStage(light);
        if (stage == null || isStageCovered(stage)) {
            return -1L;
        }

        if (!getWindowRect(stage.coordinates, SCRATCH_STAGE_RECT)
                || !SCRATCH_STAGE_RECT.intersect(SCRATCH_WINDOW_RECT)) {
            return -1L;
        }

        Rect cardRect = new Rect();
        if (!getWindowRect(light.coordinates, cardRect)) {
            return -1L;
        }
        Rect visibleCard = new Rect(cardRect);
        if (!visibleCard.intersect(SCRATCH_STAGE_RECT)
                || visibleCard.width() < MIN_SAMPLE_PX
                || visibleCard.height() < MIN_SAMPLE_PX) {
            return -1L;
        }

        if (light.asking) {
            return speed.sampleMillis;
        }

        final boolean moved = cardRect.left != light.lastSampleX || cardRect.top != light.lastSampleY;
        light.lastSampleX = cardRect.left;
        light.lastSampleY = cardRect.top;
        if (moved) {
            light.stir();
        }

        // Wait for scrolling to settle and let still cards rest, while still giving a brand-new
        // card its first sample right away.
        if (light.seen != null) {
            if (moved) {
                return speed.sampleMillis;
            }
            if (now < light.restUntil) {
                return light.restUntil - now;
            }
        }

        LayoutCoordinates media = light.findPrimaryMedia();
        if (media != null) {
            sampleMediaCard(window, light, media, SCRATCH_STAGE_RECT, videoViews);
        } else {
            samplePlainCard(window, light, cardRect, visibleCard, videoViews);
        }
        return speed.sampleMillis;
    }

    private static void sampleMediaCard(Window window, CardLight light, LayoutCoordinates media,
                                        Rect visibleStage, List<View> videoViews) {
        Rect mediaRect = new Rect();
        if (!getWindowRect(media, mediaRect)) {
            return;
        }

        Rect visibleMedia = new Rect(mediaRect);
        final boolean mediaVisible = visibleMedia.intersect(visibleStage)
                && visibleMedia.width() >= MIN_SAMPLE_PX
                && visibleMedia.height() >= MIN_SAMPLE_PX;
        if (!mediaVisible) {
            return;
        }

        View videoView = findMatchingVideoView(videoViews, mediaRect);
        if (videoView != null) {
            light.hasVideo = true;
            copyFromVideoOrWindow(window, light, videoView, visibleMedia);
            return;
        }

        light.hasVideo = false;
        // Avoid replacing a full-photo glow with a thin sliver peeking at the edge of the feed.
        if (light.seen != null && light.lastSampleWasMedia
                && visibleMedia.height() < mediaRect.height() * MIN_RESAMPLE_VISIBLE_FRACTION) {
            return;
        }
        copyFromWindow(window, light, visibleMedia, true);
    }

    private static void samplePlainCard(Window window, CardLight light, Rect cardRect,
                                        Rect visibleCard, List<View> videoViews) {
        // Embedded players without a feed media tag still expose a TextureView or SurfaceView.
        View videoView = findMatchingVideoView(videoViews, cardRect);
        if (videoView != null) {
            light.hasVideo = true;
            copyFromVideoOrWindow(window, light, videoView, visibleCard);
            return;
        }

        light.hasVideo = false;
        copyFromWindow(window, light, visibleCard, false);
    }

    private static void copyFromVideoOrWindow(Window window, CardLight light, View videoView,
                                              Rect fallbackRect) {
        Bitmap target = light.ensureCopyBitmap();
        if (videoView instanceof TextureView textureView) {
            if (textureView.isAvailable() && textureView.getBitmap(target) != null) {
                int[] pixels = readPixels(target);
                if (!isAllDark(pixels)) {
                    onSampleReady(light, pixels, true);
                    return;
                }
            }
            // Before the first decoded frame, the poster thumbnail is drawn in the window.
            copyFromWindow(window, light, fallbackRect, true);
            return;
        }

        if (videoView instanceof SurfaceView surfaceView) {
            Surface surface = surfaceView.getHolder().getSurface();
            if (surface != null && surface.isValid()) {
                light.asking = true;
                Rect fallback = new Rect(fallbackRect);
                try {
                    PixelCopy.request(surface, target, result -> {
                        light.asking = false;
                        if (!isSampleStillValid(light)) {
                            return;
                        }
                        try {
                            if (result == PixelCopy.SUCCESS) {
                                int[] pixels = readPixels(target);
                                if (!isAllDark(pixels)) {
                                    onSampleReady(light, pixels, true);
                                    return;
                                }
                            }
                            copyFromWindow(window, light, fallback, true);
                        } catch (Exception ex) {
                            Logger.printException(() -> "AmbientCardLight surface copy failure", ex);
                        }
                    }, MAIN_HANDLER);
                    return;
                } catch (IllegalArgumentException ignored) {
                    light.asking = false;
                }
            }
        }

        copyFromWindow(window, light, fallbackRect, true);
    }

    private static void copyFromWindow(Window window, CardLight light, Rect sourceRect, boolean isMedia) {
        View decorView = window.peekDecorView();
        if (decorView == null || light.asking) {
            return;
        }
        Rect clamped = new Rect(sourceRect);
        if (!clamped.intersect(0, 0, decorView.getWidth(), decorView.getHeight())
                || clamped.width() < MIN_SAMPLE_PX
                || clamped.height() < MIN_SAMPLE_PX) {
            return;
        }

        Bitmap target = light.ensureCopyBitmap();
        light.asking = true;
        try {
            PixelCopy.request(window, clamped, target, result -> {
                light.asking = false;
                if (result != PixelCopy.SUCCESS || !isSampleStillValid(light)) {
                    return;
                }
                try {
                    onSampleReady(light, readPixels(target), isMedia);
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight sample apply failure", ex);
                }
            }, MAIN_HANDLER);
        } catch (IllegalArgumentException ignored) {
            light.asking = false;
        }
    }

    private static boolean isSampleStillValid(CardLight light) {
        return isMainResumed
                && light.coordinates.patch_isAttached()
                && cards.get(light.coordinates) == light;
    }

    private static void onSampleReady(CardLight light, int[] pixels, boolean isMedia) {
        final long now = SystemClock.uptimeMillis();
        final boolean modeChanged = light.lastSampleWasMedia != isMedia;
        if (!modeChanged && light.seen != null && areSamplesClose(light.seen, pixels)) {
            light.rest(now);
            return;
        }

        light.stir();
        light.seen = pixels;
        light.lastSampleWasMedia = isMedia;

        Rect kept = trimDarkEdges(pixels);
        light.mediaFillsSample = isMedia && kept != null
                && kept.left == 0 && kept.top == 0
                && kept.right == SAMPLE && kept.bottom == SAMPLE;

        final boolean liftForDarkText = !isMedia && RoundedPostCardsPatch.isDarkTheme();
        if (kept == null && !liftForDarkText) {
            if (light.face == null || light.current == null) {
                return;
            }
            // Fade out in the current colors instead of turning muddy on light themes.
            int[] transparent = new int[SIDE * SIDE];
            for (int i = 0; i < transparent.length; i++) {
                transparent[i] = light.current[i] & 0x00FFFFFF;
            }
            light.startFade(transparent, now);
            bumpDrawTick();
            scheduleFadeIfNeeded();
            return;
        }

        int[] target = buildGlowFace(pixels, kept, liftForDarkText);
        light.startFade(target, now);
        bumpDrawTick();
        scheduleFadeIfNeeded();
    }

    private static int[] readPixels(Bitmap bitmap) {
        int[] pixels = new int[SAMPLE * SAMPLE];
        bitmap.getPixels(pixels, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE);
        return pixels;
    }

    private static List<View> collectVisibleVideoViews(View root) {
        List<View> found = new ArrayList<>(2);
        int[] budget = {MAX_VIEW_WALK};
        walkForVideoViews(root, found, budget);
        return found;
    }

    private static void walkForVideoViews(View view, List<View> out, int[] budget) {
        if (budget[0]-- <= 0 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof TextureView || view instanceof SurfaceView) {
            if (view.isShown() && view.getWidth() >= MIN_SAMPLE_PX && view.getHeight() >= MIN_SAMPLE_PX) {
                out.add(view);
            }
            return;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                walkForVideoViews(group.getChildAt(i), out, budget);
            }
        }
    }

    @Nullable
    private static View findMatchingVideoView(List<View> videoViews, Rect containerInWindow) {
        if (videoViews.isEmpty()) {
            return null;
        }
        View best = null;
        long bestOverlap = 0L;
        for (View view : videoViews) {
            view.getLocationInWindow(SCRATCH_LOCATION);
            final int left = SCRATCH_LOCATION[0];
            final int top = SCRATCH_LOCATION[1];
            final int width = view.getWidth();
            final int height = view.getHeight();
            // Reject fullscreen players or unrelated overlays larger than this card's media box.
            if (width > containerInWindow.width() * MAX_VIDEO_OVERSIZE
                    || height > containerInWindow.height() * MAX_VIDEO_OVERSIZE) {
                continue;
            }
            SCRATCH_VIEW_RECT.set(left, top, left + width, top + height);
            if (!SCRATCH_VIEW_RECT.intersect(containerInWindow)) {
                continue;
            }
            final long overlap = (long) SCRATCH_VIEW_RECT.width() * SCRATCH_VIEW_RECT.height();
            if (overlap > bestOverlap) {
                bestOverlap = overlap;
                best = view;
            }
        }
        return best;
    }

    // endregion

    // region Glow bitmap generation (adapted from HushGram).

    private static boolean areSamplesClose(int[] previous, int[] fresh) {
        long delta = 0L;
        for (int i = 0; i < previous.length; i++) {
            final int a = previous[i];
            final int b = fresh[i];
            delta += Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF))
                    + Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF))
                    + Math.abs((a & 0xFF) - (b & 0xFF));
        }
        return delta < (long) CHANGE_THRESHOLD * 3L * previous.length;
    }

    private static boolean isAllDark(int[] pixels) {
        for (int pixel : pixels) {
            if (!isDarkPixel(pixel)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDarkPixel(int pixel) {
        return ((pixel >> 16) & 0xFF) <= BLACK_THRESHOLD
                && ((pixel >> 8) & 0xFF) <= BLACK_THRESHOLD
                && (pixel & 0xFF) <= BLACK_THRESHOLD;
    }

    @Nullable
    private static Rect trimDarkEdges(int[] pixels) {
        int top = 0;
        int bottom = SAMPLE;
        int left = 0;
        int right = SAMPLE;
        final int minSpan = Math.max(1, SAMPLE / 4);

        while (bottom - top > minSpan && isDarkRow(pixels, top, 0, SAMPLE)) {
            top++;
        }
        while (bottom - top > minSpan && isDarkRow(pixels, bottom - 1, 0, SAMPLE)) {
            bottom--;
        }
        while (right - left > minSpan && isDarkColumn(pixels, left, top, bottom)) {
            left++;
        }
        while (right - left > minSpan && isDarkColumn(pixels, right - 1, top, bottom)) {
            right--;
        }

        for (int y = top; y < bottom; y++) {
            if (!isDarkRow(pixels, y, left, right)) {
                return new Rect(left, top, right, bottom);
            }
        }
        return null;
    }

    private static boolean isDarkRow(int[] pixels, int y, int fromX, int toX) {
        final int rowStart = y * SAMPLE;
        for (int x = fromX; x < toX; x++) {
            if (!isDarkPixel(pixels[rowStart + x])) {
                return false;
            }
        }
        return true;
    }

    private static boolean isDarkColumn(int[] pixels, int x, int fromY, int toY) {
        for (int y = fromY; y < toY; y++) {
            if (!isDarkPixel(pixels[y * SAMPLE + x])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds a SIDE x SIDE glow bitmap with the trimmed sample in the center, its edge colors
     * carried outward into the RING border, two passes of separable box blur, and a quadratic
     * alpha falloff from 255 at the sample edge to 0 at the outermost texel.
     */
    private static int[] buildGlowFace(int[] pixels, @Nullable Rect kept, boolean liftForDarkText) {
        int[] out = new int[SIDE * SIDE];
        if (kept != null) {
            final int keptWidth = kept.width();
            final int keptHeight = kept.height();
            for (int y = 0; y < SIDE; y++) {
                final int sampleY = kept.top + clamp(y - RING, 0, SAMPLE - 1) * keptHeight / SAMPLE;
                final int srcRow = sampleY * SAMPLE;
                final int dstRow = y * SIDE;
                for (int x = 0; x < SIDE; x++) {
                    final int sampleX = kept.left + clamp(x - RING, 0, SAMPLE - 1) * keptWidth / SAMPLE;
                    out[dstRow + x] = pixels[srcRow + sampleX];
                }
            }
            for (int pass = 0; pass < 2; pass++) {
                out = boxBlur(out, 2, true);
                out = boxBlur(out, 2, false);
            }
        }

        for (int i = 0; i < out.length; i++) {
            int rgb = out[i] & 0x00FFFFFF;
            if (liftForDarkText) {
                rgb = liftDarkTextColor(rgb);
            }
            out[i] = (RING_ALPHA[i] << 24) | rgb;
        }
        return out;
    }

    private static int liftDarkTextColor(int rgb) {
        final int r = (rgb >> 16) & 0xFF;
        final int g = (rgb >> 8) & 0xFF;
        final int b = rgb & 0xFF;
        final int luma = (r * 54 + g * 183 + b * 19) >> 8;
        if (luma >= TEXT_CARD_MIN_LUMA) {
            return rgb;
        }
        final int lift = TEXT_CARD_MIN_LUMA - luma;
        return (Math.min(255, r + lift) << 16)
                | (Math.min(255, g + lift) << 8)
                | Math.min(255, b + lift);
    }

    private static int[] boxBlur(int[] in, int radius, boolean horizontal) {
        int[] out = new int[in.length];
        final int window = radius * 2 + 1;
        for (int line = 0; line < SIDE; line++) {
            for (int i = 0; i < SIDE; i++) {
                int r = 0;
                int g = 0;
                int b = 0;
                for (int k = -radius; k <= radius; k++) {
                    final int at = clamp(i + k, 0, SIDE - 1);
                    final int pixel = horizontal ? in[line * SIDE + at] : in[at * SIDE + line];
                    r += (pixel >> 16) & 0xFF;
                    g += (pixel >> 8) & 0xFF;
                    b += pixel & 0xFF;
                }
                final int value = ((r / window) << 16) | ((g / window) << 8) | (b / window);
                if (horizontal) {
                    out[line * SIDE + i] = value;
                } else {
                    out[i * SIDE + line] = value;
                }
            }
        }
        return out;
    }

    private static int[] buildRingAlphaTable() {
        int[] table = new int[SIDE * SIDE];
        // Divide by (RING - 0.5f) so the outermost texel center reaches 0 with no visible border.
        final float maxDistance = RING - 0.5f;
        for (int y = 0; y < SIDE; y++) {
            final float down = distanceOutsideSample(y);
            for (int x = 0; x < SIDE; x++) {
                final float across = distanceOutsideSample(x);
                if (across == 0f && down == 0f) {
                    table[y * SIDE + x] = 255;
                    continue;
                }
                final float distance = Math.min(1f, (float) Math.hypot(across, down) / maxDistance);
                final float falloff = 1f - distance;
                table[y * SIDE + x] = Math.round(255f * falloff * falloff);
            }
        }
        return table;
    }

    private static float distanceOutsideSample(int cell) {
        final float middle = cell + 0.5f;
        return Math.max(0f, Math.max(RING - middle, middle - (RING + SAMPLE)));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // endregion

    // region Drawing.

    private static int getConfiguredStrength() {
        final int percent = SeekBarPreference.clampToRange(Settings.FEED_CARDS_AMBIENT_INTENSITY);
        return Math.round(255f * percent / 100f);
    }

    private static void drawOuterGlows(ContentDrawScope scope, FeedStage stage) {
        AmbientArea area = Settings.FEED_CARDS_AMBIENT_AREA.get();
        if (!area.includesOutside() || cards.isEmpty() || !stage.coordinates.patch_isAttached()) {
            return;
        }

        final long size = scope.patch_getSize();
        final float feedWidth = unpackFirst(size);
        final float feedHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (feedWidth <= 0f || feedHeight <= 0f || density <= 0f) {
            return;
        }

        final float spreadPx = Settings.FEED_CARDS_AMBIENT_SPREAD.get().dp * density;
        final float cornerPx = RoundedPostCardsPatch.getCornerDp() * density;
        final int strength = getConfiguredStrength();
        if (strength <= 0 || spreadPx <= 0f) {
            return;
        }

        Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
        final int saved = canvas.save();
        canvas.clipRect(0f, 0f, feedWidth, feedHeight);
        try {
            for (CardLight light : cards.values()) {
                Bitmap face = light.face;
                if (face == null || !light.coordinates.patch_isAttached() || light.isHiddenOrStacked()) {
                    continue;
                }
                if (resolveStage(light) != stage) {
                    continue;
                }
                if (!getRelativeRect(stage.coordinates, light.coordinates, SCRATCH_CARD_RECT)) {
                    continue;
                }
                if (SCRATCH_CARD_RECT.bottom + spreadPx <= 0f
                        || SCRATCH_CARD_RECT.top - spreadPx >= feedHeight
                        || SCRATCH_CARD_RECT.right + spreadPx <= 0f
                        || SCRATCH_CARD_RECT.left - spreadPx >= feedWidth) {
                    continue;
                }

                final float scale = light.lastSampleWasMedia ? 1f : TEXT_OUTER_ALPHA_SCALE;
                final int alpha = Math.round(strength * scale);
                if (alpha <= 0) {
                    continue;
                }
                GLOW_PAINT.setAlpha(alpha);
                drawNinePatchGlow(canvas, face, SCRATCH_CARD_RECT, spreadPx, cornerPx);
            }
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    private static void drawInnerGlow(ContentDrawScope scope, CardLight light) {
        Bitmap face = light.face;
        if (face == null || !Settings.FEED_CARDS_AMBIENT_AREA.get().includesInside()) {
            return;
        }

        final long size = scope.patch_getSize();
        final float cardWidth = unpackFirst(size);
        final float cardHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (cardWidth <= 0f || cardHeight <= 0f || density <= 0f) {
            return;
        }

        final float spreadPx = Settings.FEED_CARDS_AMBIENT_SPREAD.get().dp * density;
        final int strength = getConfiguredStrength();
        if (strength <= 0 || spreadPx <= 0f) {
            return;
        }

        Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
        final int saved = canvas.save();
        canvas.clipRect(0f, 0f, cardWidth, cardHeight);
        try {
            LayoutCoordinates media = light.findPrimaryMedia();
            if (media != null && light.lastSampleWasMedia
                    && getRelativeRect(light.coordinates, media, SCRATCH_MEDIA_RECT)) {
                final int alpha = Math.round(strength * INNER_MEDIA_ALPHA_SCALE);
                if (alpha > 0) {
                    GLOW_PAINT.setAlpha(alpha);
                    final float mediaCornerPx = light.mediaFillsSample
                            ? Math.min(MEDIA_CORNER_DP * density,
                            Math.min(SCRATCH_MEDIA_RECT.width(), SCRATCH_MEDIA_RECT.height()) * 0.25f)
                            : 0f;
                    drawNinePatchGlow(canvas, face, SCRATCH_MEDIA_RECT, spreadPx, mediaCornerPx);
                }
            } else {
                final int alpha = Math.round(strength * TEXT_INNER_ALPHA_SCALE);
                if (alpha > 0) {
                    GLOW_PAINT.setAlpha(alpha);
                    final float depth = Math.min(
                            Math.min(spreadPx * 0.5f, TEXT_INNER_MAX_DP * density),
                            Math.min(cardWidth, cardHeight) * 0.5f);
                    drawInwardEdgeGlow(canvas, face, cardWidth, cardHeight, depth);
                }
            }
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    /**
     * Draws the eight outer 9-patch pieces around {@code lit} so the corners stay square
     * regardless of aspect ratio, plus optional top/bottom strips tucked under rounded corners.
     */
    private static void drawNinePatchGlow(Canvas canvas, Bitmap face, RectF lit,
                                          float spread, float corner) {
        PATCH_X[0] = lit.left - spread;
        PATCH_X[1] = lit.left;
        PATCH_X[2] = lit.right;
        PATCH_X[3] = lit.right + spread;
        PATCH_Y[0] = lit.top - spread;
        PATCH_Y[1] = lit.top;
        PATCH_Y[2] = lit.bottom;
        PATCH_Y[3] = lit.bottom + spread;

        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                if (row == 1 && col == 1) {
                    continue;
                }
                SRC_RECT.set(NINE_PATCH_CELLS[col], NINE_PATCH_CELLS[row],
                        NINE_PATCH_CELLS[col + 1], NINE_PATCH_CELLS[row + 1]);
                DST_RECT.set(PATCH_X[col], PATCH_Y[row], PATCH_X[col + 1], PATCH_Y[row + 1]);
                canvas.drawBitmap(face, SRC_RECT, DST_RECT, GLOW_PAINT);
            }
        }

        final float strip = Math.min(corner, lit.height() * 0.5f);
        if (strip > 0f) {
            SRC_RECT.set(RING, RING, RING + SAMPLE, RING + 1);
            DST_RECT.set(lit.left, lit.top, lit.right, lit.top + strip);
            canvas.drawBitmap(face, SRC_RECT, DST_RECT, GLOW_PAINT);

            SRC_RECT.set(RING, RING + SAMPLE - 1, RING + SAMPLE, RING + SAMPLE);
            DST_RECT.set(lit.left, lit.bottom - strip, lit.right, lit.bottom);
            canvas.drawBitmap(face, SRC_RECT, DST_RECT, GLOW_PAINT);
        }
    }

    /**
     * Draws a soft inward glow from all four edges of a card that has no media box, flipping
     * each outer ring strip so it peaks at the card edge and fades cleanly to the interior.
     */
    private static void drawInwardEdgeGlow(Canvas canvas, Bitmap face,
                                           float width, float height, float depth) {
        if (depth <= 0f) {
            return;
        }
        drawFlippedStrip(canvas, face, RING, 0, RING + SAMPLE, RING,
                0f, 0f, width, depth, false, true);
        drawFlippedStrip(canvas, face, RING, RING + SAMPLE, RING + SAMPLE, SIDE,
                0f, height - depth, width, height, false, true);
        drawFlippedStrip(canvas, face, 0, RING, RING, RING + SAMPLE,
                0f, 0f, depth, height, true, false);
        drawFlippedStrip(canvas, face, RING + SAMPLE, RING, SIDE, RING + SAMPLE,
                width - depth, 0f, width, height, true, false);
    }

    private static void drawFlippedStrip(Canvas canvas, Bitmap face,
                                         int srcL, int srcT, int srcR, int srcB,
                                         float dstL, float dstT, float dstR, float dstB,
                                         boolean flipX, boolean flipY) {
        final int saved = canvas.save();
        canvas.scale(flipX ? -1f : 1f, flipY ? -1f : 1f,
                (dstL + dstR) * 0.5f, (dstT + dstB) * 0.5f);
        SRC_RECT.set(srcL, srcT, srcR, srcB);
        DST_RECT.set(dstL, dstT, dstR, dstB);
        canvas.drawBitmap(face, SRC_RECT, DST_RECT, GLOW_PAINT);
        canvas.restoreToCount(saved);
    }

    // endregion

    // region Coordinate helpers.

    private static int unpackWidth(long packedSize) {
        return (int) (packedSize >>> 32);
    }

    private static int unpackHeight(long packedSize) {
        return (int) packedSize;
    }

    private static boolean getWindowRect(LayoutCoordinates coordinates, Rect out) {
        if (!coordinates.patch_isAttached()) {
            return false;
        }
        final long size = coordinates.patch_getSize();
        final int width = unpackWidth(size);
        final int height = unpackHeight(size);
        if (width <= 0 || height <= 0) {
            return false;
        }

        final long origin;
        if (coordinates instanceof WindowLayoutCoordinates windowCoordinates) {
            origin = windowCoordinates.patch_localToWindow(0L);
        } else {
            LayoutCoordinates root = findRoot(coordinates);
            origin = root.patch_localPositionOf(coordinates, 0L);
        }
        final float originX = unpackFirst(origin);
        final float originY = unpackSecond(origin);
        if (!Float.isFinite(originX) || !Float.isFinite(originY)) {
            return false;
        }
        final int left = Math.round(originX);
        final int top = Math.round(originY);
        out.set(left, top, left + width, top + height);
        return true;
    }

    private static boolean getRelativeRect(LayoutCoordinates ancestor, LayoutCoordinates child, RectF out) {
        if (!ancestor.patch_isAttached() || !child.patch_isAttached()) {
            return false;
        }
        final long size = child.patch_getSize();
        final int width = unpackWidth(size);
        final int height = unpackHeight(size);
        if (width <= 0 || height <= 0) {
            return false;
        }
        final long topLeft = ancestor.patch_localPositionOf(child, 0L);
        final long bottomRight = ancestor.patch_localPositionOf(child, ComposeUtils.pack(width, height));
        final float left = unpackFirst(topLeft);
        final float top = unpackSecond(topLeft);
        final float right = unpackFirst(bottomRight);
        final float bottom = unpackSecond(bottomRight);
        if (!Float.isFinite(left) || !Float.isFinite(top)
                || !Float.isFinite(right) || !Float.isFinite(bottom)
                || right <= left || bottom <= top) {
            return false;
        }
        out.set(left, top, right, bottom);
        return true;
    }

    private static LayoutCoordinates findRoot(LayoutCoordinates coordinates) {
        LayoutCoordinates root = coordinates;
        LayoutCoordinates parent;
        while ((parent = root.patch_getParent()) != null) {
            root = parent;
        }
        return root;
    }

    @Nullable
    private static CardLight findOwningCard(LayoutCoordinates media) {
        LayoutCoordinates current = media;
        for (int depth = 0; depth < MAX_ANCESTOR_DEPTH; depth++) {
            if (!current.patch_isAttached()) {
                return null;
            }
            LayoutCoordinates parent = current.patch_getParent();
            if (parent == null) {
                return null;
            }
            CardLight match = cards.get(parent);
            if (match != null) {
                return match;
            }
            current = parent;
        }
        return null;
    }

    @Nullable
    private static FeedStage resolveStage(CardLight light) {
        FeedStage cached = light.stage;
        if (cached != null && cached.coordinates.patch_isAttached()
                && stages.get(cached.coordinates) == cached) {
            return cached;
        }
        if (stages.isEmpty() || !light.coordinates.patch_isAttached()) {
            light.stage = null;
            return null;
        }

        // LazyColumn adds internal layout modifiers after our onGloballyPositioned callback, so
        // walking parentLayoutCoordinates lands on LazyColumn's inner coordinator rather than
        // stage.coordinates itself. Match either directly, or via the shared parent LayoutNode
        // and matching origin/width.
        LayoutCoordinates prev = light.coordinates;
        for (int depth = 0; depth < MAX_ANCESTOR_DEPTH; depth++) {
            LayoutCoordinates parent = prev.patch_getParent();
            if (parent == null) {
                break;
            }
            FeedStage direct = stages.get(parent);
            if (direct != null && direct.coordinates.patch_isAttached()) {
                light.stage = direct;
                return direct;
            }
            for (FeedStage candidate : stages.values()) {
                if (candidate.parent == parent && candidate.matchesInnerCoordinator(prev)) {
                    light.stage = candidate;
                    return candidate;
                }
            }
            prev = parent;
        }

        light.stage = null;
        return null;
    }

    /**
     * Returns true when another feed stage was drawn more recently on top of {@code stage}
     * (for example, a post detail or subreddit feed layered above Home).
     */
    private static boolean isStageCovered(FeedStage stage) {
        if (stages.size() <= 1 || !getWindowRect(stage.coordinates, SCRATCH_STAGE_RECT)) {
            return false;
        }
        if (!SCRATCH_STAGE_RECT.intersect(SCRATCH_WINDOW_RECT)) {
            return true;
        }
        final long stageArea = (long) SCRATCH_STAGE_RECT.width() * SCRATCH_STAGE_RECT.height();
        for (FeedStage other : stages.values()) {
            if (other == stage || !other.coordinates.patch_isAttached()) {
                continue;
            }
            if (other.lastDrawOrder <= stage.lastDrawOrder
                    || other.lastVerifiedTick < stage.lastVerifiedTick) {
                continue;
            }
            if (!getWindowRect(other.coordinates, SCRATCH_OTHER_STAGE_RECT)) {
                continue;
            }
            if (SCRATCH_OTHER_STAGE_RECT.intersect(SCRATCH_STAGE_RECT)) {
                final long overlap = (long) SCRATCH_OTHER_STAGE_RECT.width() * SCRATCH_OTHER_STAGE_RECT.height();
                if (overlap * 2L >= stageArea) {
                    return true;
                }
            }
        }
        return false;
    }

    // endregion

    // region Per-feed and per-card models.

    private static final class FeedHandle {
        @Nullable
        FeedStage stage;
    }

    private static final class CardHandle {
        @Nullable
        final StackedCard stackedCard;
        @Nullable
        CardLight light;

        CardHandle(@Nullable StackedCard stackedCard) {
            this.stackedCard = stackedCard;
        }
    }

    private static final class FeedStage {
        final LayoutCoordinates coordinates;
        @Nullable
        LayoutCoordinates parent;
        int frameSeq;
        boolean scrolledThisFrame;
        long lastVerifiedTick = -1L;
        long lastVerifiedMs;
        long lastDrawOrder;

        FeedStage(LayoutCoordinates coordinates) {
            this.coordinates = coordinates;
        }

        boolean matchesInnerCoordinator(LayoutCoordinates inner) {
            if (!coordinates.patch_isAttached() || !inner.patch_isAttached()) {
                return false;
            }
            if (unpackWidth(coordinates.patch_getSize()) != unpackWidth(inner.patch_getSize())) {
                return false;
            }
            final long rel = coordinates.patch_localPositionOf(inner, 0L);
            return Math.abs(unpackFirst(rel)) <= STAGE_ORIGIN_TOLERANCE_PX
                    && Math.abs(unpackSecond(rel)) <= STAGE_ORIGIN_TOLERANCE_PX;
        }
    }

    private static final class CardLight {
        final LayoutCoordinates coordinates;
        final long createdAtMs;
        @Nullable
        FeedStage stage;
        @Nullable
        StackedCard stackedCard;
        private final List<LayoutCoordinates> mediaNodes = new ArrayList<>(1);

        float lastRelX = Float.NaN;
        float lastRelY = Float.NaN;
        int lastWidth;
        int lastHeight;
        int lastPositionFrame = -1;
        long lastPositionMs;
        long lastDrawTick = -1L;

        int lastSampleX = Integer.MIN_VALUE;
        int lastSampleY = Integer.MIN_VALUE;
        int unchangedCount;
        long restUntil;
        boolean hasVideo;
        boolean lastSampleWasMedia;
        boolean mediaFillsSample;
        boolean asking;

        @Nullable
        private Bitmap copy;
        @Nullable
        int[] seen;
        @Nullable
        Bitmap face;
        @Nullable
        private int[] before;
        @Nullable
        private int[] shown;
        @Nullable
        int[] current;
        private long fadeStartMs;
        private int fadeDurationMs;
        boolean fading;

        CardLight(LayoutCoordinates coordinates, long now) {
            this.coordinates = coordinates;
            this.createdAtMs = now;
            this.lastPositionMs = now;
        }

        Bitmap ensureCopyBitmap() {
            if (copy == null) {
                copy = Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888);
            }
            return copy;
        }

        boolean isHiddenOrStacked() {
            return stackedCard != null && (stackedCard.isInStack || stackedCard.isHidden());
        }

        boolean addMedia(LayoutCoordinates media) {
            for (int i = 0; i < mediaNodes.size(); i++) {
                if (mediaNodes.get(i) == media) {
                    return false;
                }
            }
            mediaNodes.add(media);
            stir();
            return true;
        }

        void pruneDetachedMedia() {
            for (int i = mediaNodes.size() - 1; i >= 0; i--) {
                if (!mediaNodes.get(i).patch_isAttached()) {
                    mediaNodes.remove(i);
                }
            }
        }

        @Nullable
        LayoutCoordinates findPrimaryMedia() {
            if (mediaNodes.isEmpty()) {
                return null;
            }
            final float minPx = MIN_MEDIA_DP * ComposeUtils.getDensity();
            LayoutCoordinates best = null;
            long bestArea = 0L;
            for (int i = mediaNodes.size() - 1; i >= 0; i--) {
                LayoutCoordinates candidate = mediaNodes.get(i);
                if (!candidate.patch_isAttached()) {
                    mediaNodes.remove(i);
                    continue;
                }
                final long size = candidate.patch_getSize();
                final int width = unpackWidth(size);
                final int height = unpackHeight(size);
                if (width < minPx || height < minPx) {
                    continue;
                }
                final long area = (long) width * height;
                if (area > bestArea) {
                    bestArea = area;
                    best = candidate;
                }
            }
            return best;
        }

        void stir() {
            unchangedCount = 0;
            restUntil = 0L;
        }

        void rest(long now) {
            unchangedCount++;
            if (unchangedCount < STEADY_SAMPLES || hasVideo) {
                return;
            }
            final int sampleMs = Settings.FEED_CARDS_AMBIENT_SPEED.get().sampleMillis;
            final long wait = (long) sampleMs << Math.min(unchangedCount - STEADY_SAMPLES + 1, 8);
            // Keep checking a still-loading (all-dark) card at least once a second so it lights
            // up promptly once its image arrives without resizing the placeholder.
            final long maxRest = face == null ? Math.max(sampleMs, UNLIT_MAX_REST_MS) : LONGEST_REST_MS;
            restUntil = now + Math.min(wait, maxRest);
        }

        void startFade(int[] target, long now) {
            if (face == null || before == null || shown == null || current == null) {
                face = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888);
                before = new int[SIDE * SIDE];
                shown = new int[SIDE * SIDE];
                current = new int[SIDE * SIDE];
                // Fade the first glow in from transparent in its own colors, never from black.
                for (int i = 0; i < target.length; i++) {
                    current[i] = target[i] & 0x00FFFFFF;
                }
            }
            System.arraycopy(current, 0, before, 0, current.length);
            System.arraycopy(target, 0, shown, 0, target.length);
            fadeStartMs = now;
            fadeDurationMs = Settings.FEED_CARDS_AMBIENT_SPEED.get().fadeMillis;
            fading = true;
            blend(now);
        }

        boolean blend(long now) {
            if (!fading || face == null || before == null || shown == null || current == null) {
                fading = false;
                return false;
            }
            final float progress = fadeDurationMs <= 0
                    ? 1f
                    : Math.min(1f, Math.max(0f, (now - fadeStartMs) / (float) fadeDurationMs));
            for (int i = 0; i < current.length; i++) {
                current[i] = mixArgb(before[i], shown[i], progress);
            }
            face.setPixels(current, 0, SIDE, 0, 0, SIDE, SIDE);
            if (progress >= 1f) {
                fading = false;
            }
            return fading;
        }

        private static int mixArgb(int from, int to, float progress) {
            int out = 0;
            for (int shift = 0; shift < 32; shift += 8) {
                final int a = (from >>> shift) & 0xFF;
                final int b = (to >>> shift) & 0xFF;
                out |= Math.round(a + (b - a) * progress) << shift;
            }
            return out;
        }
    }

    // endregion

    // region Compose callbacks (explicit classes, never lambdas).

    private static final class FeedPositionCallback implements Function1<LayoutCoordinates, Object> {
        private final FeedHandle handle;

        FeedPositionCallback(FeedHandle handle) {
            this.handle = handle;
        }

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached()) {
                    return null;
                }
                FeedStage stage = stages.get(coordinates);
                if (stage == null) {
                    stage = new FeedStage(coordinates);
                    stages.put(coordinates, stage);
                }
                stage.parent = coordinates.patch_getParent();
                handle.stage = stage;
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight FeedPositionCallback failure", ex);
            }
            return null;
        }
    }

    private static final class FeedStageDraw implements Function1<ContentDrawScope, Object> {
        private final FeedHandle handle;

        FeedStageDraw(FeedHandle handle) {
            this.handle = handle;
        }

        @Override
        public Object invoke(ContentDrawScope scope) {
            FeedStage stage = handle.stage;
            try {
                RoundedPostCardsPatch.drawPureBlackIfActive(scope);
                readDrawTick();
                readScrollTick();
                scrollDirtyThisFrame = false;

                if (stage != null) {
                    stage.lastDrawOrder = ++stageDrawCounter;
                    drawOuterGlows(scope, stage);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight FeedStageDraw failure", ex);
            }

            scope.patch_drawContent();

            if (stage != null) {
                try {
                    final boolean tickChanged = stage.lastVerifiedTick != drawTick;
                    if (tickChanged) {
                        stage.lastVerifiedTick = drawTick;
                        stage.lastVerifiedMs = SystemClock.uptimeMillis();
                        schedulePrune();
                    } else if (stage.scrolledThisFrame && hasMissedPositionCard(stage)) {
                        // Force one draw-tick pass so any card moved into the reuse pool is evicted.
                        postDrawBump();
                    }
                    stage.scrolledThisFrame = false;
                    stage.frameSeq++;
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight FeedStageDraw post failure", ex);
                }
            }
            return null;
        }

        private static boolean hasMissedPositionCard(FeedStage stage) {
            for (CardLight light : cards.values()) {
                if (light.stage == stage && light.lastPositionFrame != stage.frameSeq) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final class CardPositionCallback implements Function1<LayoutCoordinates, Object> {
        private static final float REUSE_JUMP_FRACTION = 0.75f;

        private final CardHandle handle;

        CardPositionCallback(CardHandle handle) {
            this.handle = handle;
        }

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached()) {
                    return null;
                }
                final long now = SystemClock.uptimeMillis();
                CardLight light = cards.get(coordinates);
                boolean isNew = light == null;
                if (isNew) {
                    light = new CardLight(coordinates, now);
                    cards.put(coordinates, light);
                }
                light.stackedCard = handle.stackedCard;
                light.lastPositionMs = now;
                handle.light = light;

                FeedStage stage = resolveStage(light);
                if (stage != null) {
                    final long rel = stage.coordinates.patch_localPositionOf(coordinates, 0L);
                    final float relX = unpackFirst(rel);
                    final float relY = unpackSecond(rel);
                    final int stageHeight = unpackHeight(stage.coordinates.patch_getSize());

                    // A single-frame jump across most of the feed means LazyColumn reused this
                    // node for a different post; start fresh so the old glow never flashes and
                    // any in-flight PixelCopy for the old post is ignored.
                    if (!isNew && !Float.isNaN(light.lastRelY) && stageHeight > 0
                            && Math.abs(relY - light.lastRelY) > stageHeight * REUSE_JUMP_FRACTION) {
                        light = new CardLight(coordinates, now);
                        light.stage = stage;
                        light.stackedCard = handle.stackedCard;
                        cards.put(coordinates, light);
                        handle.light = light;
                        isNew = true;
                        postDrawBump();
                    }

                    light.lastPositionFrame = stage.frameSeq;
                    final long size = coordinates.patch_getSize();
                    final int width = unpackWidth(size);
                    final int height = unpackHeight(size);

                    final boolean moved = Float.isNaN(light.lastRelY)
                            || Math.abs(relX - light.lastRelX) >= MIN_POSITION_DELTA_PX
                            || Math.abs(relY - light.lastRelY) >= MIN_POSITION_DELTA_PX
                            || width != light.lastWidth
                            || height != light.lastHeight;
                    if (moved) {
                        light.lastRelX = relX;
                        light.lastRelY = relY;
                        light.lastWidth = width;
                        light.lastHeight = height;
                        stage.scrolledThisFrame = true;
                        light.stir();
                        markScrollDirty();
                        wakeSampler(isNew ? INITIAL_SAMPLE_DELAY_MS
                                : Settings.FEED_CARDS_AMBIENT_SPEED.get().sampleMillis);
                    }
                } else if (isNew) {
                    wakeSampler(INITIAL_SAMPLE_DELAY_MS);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight CardPositionCallback failure", ex);
            }
            return null;
        }
    }

    private static final class CardInnerDraw implements Function1<ContentDrawScope, Object> {
        private final CardHandle handle;

        CardInnerDraw(CardHandle handle) {
            this.handle = handle;
        }

        @Override
        public Object invoke(ContentDrawScope scope) {
            try {
                readDrawTick();
                CardLight light = handle.light;
                if (light != null) {
                    light.lastDrawTick = drawTick;
                    drawInnerGlow(scope, light);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight CardInnerDraw failure", ex);
            }

            scope.patch_drawContent();
            return null;
        }
    }

    private static final class MediaPositionCallback implements Function1<LayoutCoordinates, Object> {
        private static final MediaPositionCallback INSTANCE = new MediaPositionCallback();

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached() || cards.isEmpty()) {
                    return null;
                }
                CardLight owner = findOwningCard(coordinates);
                if (owner != null && owner.addMedia(coordinates)) {
                    postDrawBump();
                    wakeSampler(INITIAL_SAMPLE_DELAY_MS);
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight MediaPositionCallback failure", ex);
            }
            return null;
        }
    }

    private static final class LifecycleTracker implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
        }

        @Override
        public void onActivityStarted(@NonNull Activity activity) {
        }

        @Override
        public void onActivityResumed(@NonNull Activity activity) {
            if (getMainActivity() == activity) {
                isMainResumed = true;
                scrollDirtyThisFrame = false;
                postDrawBump();
                wakeSampler(INITIAL_SAMPLE_DELAY_MS);
                scheduleFadeIfNeeded();
            }
        }

        @Override
        public void onActivityPaused(@NonNull Activity activity) {
            onMainActivityPaused(activity);
        }

        @Override
        public void onActivityStopped(@NonNull Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(@NonNull Activity activity) {
            onMainActivityDestroyed(activity);
        }
    }

    // endregion
}
