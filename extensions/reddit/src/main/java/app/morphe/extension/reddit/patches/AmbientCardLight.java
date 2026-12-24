/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 *
 * Sampling, edge-blur, and fade algorithm adapted from HushGram
 * (https://github.com/SysAdminDoc/HushGram, AmbientLight.java and ReelBlurBars.java, GPL-3.0).
 */

package app.morphe.extension.reddit.patches;

import static app.morphe.extension.reddit.utils.ComposeUtils.unpackFirst;
import static app.morphe.extension.reddit.utils.ComposeUtils.unpackSecond;

import android.app.Activity;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Build;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.AmbientArea;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.AmbientColorMode;
import app.morphe.extension.reddit.patches.RoundedPostCardsPatch.AmbientTarget;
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
 * Each lit card is sampled into a tiny 16x16 bitmap (from its primary photo, video, gallery,
 * or thumbnail when present, or from the card itself for text-only posts). The glow can use
 * either one dominant color across the whole card or each edge's own blurred colors, and falls
 * back to a soft light gray for text-only or mostly-black cards. Corners are drawn with
 * radial and linear gradients matching the exact rounded-rectangle radius, and the glow can
 * follow either only the middle card in the feed or every visible card.
 * <p>
 * All methods run on the main thread. Function1 implementations are explicit classes created
 * lazily, never lambdas and never during class initialization.
 */
final class AmbientCardLight {

    // region Constants.

    /**
     * Maximum number of visible cards sampled per tick when all visible cards are lit.
     */
    private static final int MAX_LIGHTS = 8;

    /**
     * Each sampled copy (and blurred edge-color bitmap) is SAMPLE pixels square.
     */
    private static final int SAMPLE = 16;
    private static final int SAMPLE_COUNT = SAMPLE * SAMPLE;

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
    private static final int MAX_FAILED_COPIES_BEFORE_FALLBACK = 3;
    private static final long LONGEST_REST_MS = 4000L;
    private static final long UNLIT_MAX_REST_MS = 1000L;
    private static final long FADE_FRAME_MS = 16L;
    private static final long INITIAL_SAMPLE_DELAY_MS = 40L;

    private static final int MIN_FOCUS_FADE_MS = 120;
    private static final int MAX_FOCUS_FADE_MS = 500;
    private static final float FOCUS_FADE_SCALE = 0.6f;
    private static final float FOCUS_HYSTERESIS_DP = 24f;
    private static final float HORIZONTAL_TIE_WEIGHT = 0.25f;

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
     * Inner glow stays softer so titles and icons remain easy to read.
     */
    private static final float INNER_MEDIA_ALPHA_SCALE = 0.75f;
    private static final float FALLBACK_OUTER_ALPHA_SCALE = 0.85f;
    private static final float TEXT_INNER_ALPHA_SCALE = 0.45f;
    private static final float TEXT_INNER_MAX_DP = 36f;
    private static final float MEDIA_CORNER_DP = 16f;

    /**
     * Default soft gray glow when a card is text-only, mostly black, or cannot be sampled.
     */
    private static final int FALLBACK_GRAY_DARK_THEME = 0x00B0B0B6;
    private static final int FALLBACK_GRAY_LIGHT_THEME = 0x008E8E93;
    private static final int FALLBACK_GRAY_LUMA = 176;

    /**
     * Dominant-color and mostly-black detection thresholds.
     */
    private static final int HUE_BUCKETS = 12;
    private static final int MIN_VISIBLE_VALUE = 36;
    private static final int MIN_COLORFUL_CHROMA = 28;
    private static final float MIN_COLORFUL_SATURATION = 0.18f;
    private static final float MIN_COLORFUL_FRACTION_MEDIA = 0.04f;
    private static final float MIN_COLORFUL_FRACTION_TEXT = 0.12f;
    private static final int MIN_VIVID_VALUE = 128;
    private static final int MIN_NEUTRAL_VALUE = 150;
    private static final int MOSTLY_BLACK_AVG_VALUE = 55;

    /**
     * Gradient falloff sampling resolution and shader cache limits.
     */
    private static final int FALLOFF_STEPS = 10;
    private static final int RATIO_SCALE = 1000;
    private static final int MAX_RATIO_KEY = 990;
    private static final int MAX_CACHED_GRADIENTS = 8;

    private static final int TICK_MASK = 0x3FFFFFFF;

    private static final String[] MEDIA_TAG_SUFFIXES = {
            "_self_image",
            "_media_video",
            "_media_gif",
            "_image_gallery",
            "_content_link_image",
            "_preview_media",
            "_link_thumbnail",
            "_thumbnail"
    };
    private static final String LEGACY_IMAGE_TAG = "post_image";

    // endregion

    // region Shared main-thread state.

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static final Map<LayoutCoordinates, CardLight> cards = new IdentityHashMap<>();
    private static final Map<LayoutCoordinates, FeedStage> stages = new IdentityHashMap<>();

    /**
     * Intentionally omits ANTI_ALIAS_FLAG so adjacent corner and edge drawRect tiles share
     * fractional boundaries with zero hairline seam. The rounded arc itself comes from the
     * radial gradient shader, which is smooth per pixel.
     */
    private static final Paint GLOW_PAINT = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private static final Matrix GRAD_MATRIX = new Matrix();
    private static final Matrix COLOR_MATRIX = new Matrix();

    private static final LinearGradient VERTICAL_EDGE_GRADIENT = buildUnitEdgeGradient(false);
    private static final LinearGradient HORIZONTAL_EDGE_GRADIENT = buildUnitEdgeGradient(true);
    private static final Map<Integer, RadialGradient> outerCornerGradients = new HashMap<>(4);
    private static final Map<Integer, RadialGradient> innerCornerGradients = new HashMap<>(4);
    private static int cachedTintRgb = -1;
    @Nullable
    private static ColorFilter cachedTintFilter;

    private static final RectF SCRATCH_CARD_RECT = new RectF();
    private static final RectF SCRATCH_MEDIA_RECT = new RectF();
    private static final RectF SCRATCH_FOCUS_RECT = new RectF();
    private static final Rect SCRATCH_WINDOW_RECT = new Rect();
    private static final Rect SCRATCH_STAGE_RECT = new Rect();
    private static final Rect SCRATCH_OTHER_STAGE_RECT = new Rect();
    private static final Rect SCRATCH_VIEW_RECT = new Rect();
    private static final int[] SCRATCH_LOCATION = new int[2];

    private static final Runnable SAMPLE_TICK = AmbientCardLight::runSampleTick;
    private static final Runnable FADE_TICK = AmbientCardLight::runFadeTick;
    private static final Runnable PRUNE_TICK = AmbientCardLight::runPruneTick;
    private static final Runnable FOCUS_TICK = AmbientCardLight::runFocusTick;
    private static final Runnable POSTED_DRAW_BUMP = AmbientCardLight::runPostedDrawBump;

    @Nullable
    private static WeakReference<Activity> mainActivityRef;
    private static boolean lifecycleRegistered;
    private static boolean isMainResumed;

    private static boolean sampleScheduled;
    private static long nextSampleAtMs;
    private static boolean fadeScheduled;
    private static boolean pruneScheduled;
    private static boolean focusScheduled;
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
        refreshForSettings();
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
        CardHandle handle = new CardHandle(stackedCard, false, null);
        Object result = ((CardModifier) modifier).patch_onGloballyPositioned(new CardPositionCallback(handle));
        return ((Modifier) result).patch_drawWithContent(new CardInnerDraw(handle));
    }

    /**
     * Attaches position tracking, tight hero glow, and 1dp glass-rim drawing to a One Card post slot.
     */
    static Object attachOneCard(Object modifier, @Nullable String postKey) {
        ensureStates();
        CardHandle handle = new CardHandle(null, true, postKey);
        Object result = ((CardModifier) modifier).patch_onGloballyPositioned(new CardPositionCallback(handle));
        return ((Modifier) result).patch_drawWithContent(new CardInnerDraw(handle));
    }

    static final int ONE_CARD_ROLE_MEDIA = 0;
    static final int ONE_CARD_ROLE_TEXT = 1;
    static final int ONE_CARD_ROLE_CONTENT = 2;
    static final int ONE_CARD_ROLE_FOOTER = 3;

    private static final int SLOWEST_SAMPLE_MS = 1200;
    private static final int FASTEST_SAMPLE_MS = 100;
    private static final int SLOWEST_FADE_MS = 1500;
    private static final int FASTEST_FADE_MS = 120;

    /**
     * Tracks a One Card post's section Box (media hero, text hero, link/title content, or footer).
     */
    static Object trackOneCardNode(Object modifier, int role) {
        OneCardHeroCallback callback = switch (role) {
            case ONE_CARD_ROLE_MEDIA -> OneCardHeroCallback.MEDIA;
            case ONE_CARD_ROLE_TEXT -> OneCardHeroCallback.TEXT;
            case ONE_CARD_ROLE_CONTENT -> OneCardHeroCallback.CONTENT;
            default -> OneCardHeroCallback.FOOTER;
        };
        return ((CardModifier) modifier).patch_onGloballyPositioned(callback);
    }

    /**
     * Requests a redraw of tracked cards on the next main-thread turn.
     */
    static void requestRedraw() {
        postDrawBump();
    }

    /**
     * @return Opaque ARGB accent color of the focused card, slightly lifted for OLED readability.
     */
    static int getFocusedAccentColor() {
        FeedStage latest = null;
        for (FeedStage stage : stages.values()) {
            if (!stage.coordinates.patch_isAttached() || stage.focusedCard == null) {
                continue;
            }
            if (latest == null || stage.lastDrawOrder > latest.lastDrawOrder) {
                latest = stage;
            }
        }
        final boolean isDark = RoundedPostCardsPatch.isDarkTheme();
        if (latest != null && latest.focusedCard != null
                && latest.focusedCard.hasColor && !latest.focusedCard.isFallbackGlow) {
            final int lifted = isDark
                    ? CardLight.mixRgb(latest.focusedCard.singleCurrent, 0x00FFFFFF, 0.18f)
                    : CardLight.mixRgb(latest.focusedCard.singleCurrent, 0x00000000, 0.12f);
            return 0xFF000000 | lifted;
        }
        return isDark ? 0xFFE1E4EB : 0xFF22242A;
    }

    private static AmbientColorMode getEffectiveColorMode() {
        return OneCardFeedPatch.isEnabled()
                ? AmbientColorMode.SINGLE
                : Settings.FEED_CARDS_AMBIENT_COLOR_MODE.get();
    }

    private static AmbientArea getEffectiveArea() {
        return OneCardFeedPatch.isEnabled()
                ? AmbientArea.INSIDE
                : Settings.FEED_CARDS_AMBIENT_AREA.get();
    }

    private static AmbientTarget getEffectiveTarget() {
        return OneCardFeedPatch.isEnabled()
                ? AmbientTarget.CENTER
                : Settings.FEED_CARDS_AMBIENT_TARGET.get();
    }

    static float getConfiguredSpreadDp() {
        return SeekBarPreference.clampToRange(Settings.FEED_CARDS_AMBIENT_SPREAD_DP);
    }

    private static float getEffectiveSpreadDp() {
        return OneCardFeedPatch.isEnabled()
                ? OneCardFeedPatch.getEffectiveGlowSpreadDp()
                : getConfiguredSpreadDp();
    }

    private static int getEffectiveSampleMillis() {
        return computeSampleMillis(SeekBarPreference.clampToRange(Settings.FEED_CARDS_AMBIENT_SPEED_PERCENT));
    }

    private static int getEffectiveFadeMillis() {
        return computeFadeMillis(SeekBarPreference.clampToRange(Settings.FEED_CARDS_AMBIENT_SPEED_PERCENT));
    }

    /**
     * Maps the 0..100% speed slider smoothly (exponentially) so 50% matches the old Medium pace.
     */
    static int computeSampleMillis(int speedPercent) {
        return interpolateMillis(SLOWEST_SAMPLE_MS, FASTEST_SAMPLE_MS, speedPercent);
    }

    static int computeFadeMillis(int speedPercent) {
        return interpolateMillis(SLOWEST_FADE_MS, FASTEST_FADE_MS, speedPercent);
    }

    private static int interpolateMillis(int slowestMs, int fastestMs, int speedPercent) {
        final double t = clamp(speedPercent, 0, 100) / 100.0;
        return (int) Math.round(slowestMs * Math.pow((double) fastestMs / slowestMs, t));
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

    // region Lifecycle, settings refresh, and scheduling.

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

    /**
     * Applies any ambient sub-setting changes (color mode, lit cards, area, intensity, spread,
     * speed) immediately upon returning to the feed without requiring a restart.
     */
    private static void refreshForSettings() {
        final long now = SystemClock.uptimeMillis();
        AmbientColorMode mode = getEffectiveColorMode();
        for (CardLight light : cards.values()) {
            if (light.lastColorMode != mode) {
                if (light.seen != null) {
                    applySample(light, light.seen, light.lastSampleWasMedia, mode, now);
                } else if (light.hasColor) {
                    applyFallback(light, mode, now);
                }
            }
        }
        updateAllStagesFocus(now);
        postDrawBump();
        wakeSampler(INITIAL_SAMPLE_DELAY_MS);
        scheduleFadeIfNeeded();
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
        outerCornerGradients.clear();
        innerCornerGradients.clear();
        cachedTintRgb = -1;
        cachedTintFilter = null;
    }

    @Nullable
    private static Activity getMainActivity() {
        return mainActivityRef == null ? null : mainActivityRef.get();
    }

    private static void stopTimers() {
        MAIN_HANDLER.removeCallbacks(SAMPLE_TICK);
        MAIN_HANDLER.removeCallbacks(FADE_TICK);
        MAIN_HANDLER.removeCallbacks(PRUNE_TICK);
        MAIN_HANDLER.removeCallbacks(FOCUS_TICK);
        sampleScheduled = false;
        fadeScheduled = false;
        pruneScheduled = false;
        focusScheduled = false;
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
            if (light.colorFading || light.focusFading) {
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

    private static void scheduleFocusUpdate() {
        if (focusScheduled || !isMainResumed) {
            return;
        }
        focusScheduled = true;
        MAIN_HANDLER.post(FOCUS_TICK);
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
        if (OneCardFeedPatch.isEnabled()) {
            OneCardFeedPatch.onAccentColorChanged(getFocusedAccentColor());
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
        if (scrollDirtyThisFrame || !getEffectiveArea().includesOutside()) {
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

    private static void runFocusTick() {
        focusScheduled = false;
        if (!isMainResumed) {
            return;
        }
        try {
            if (updateAllStagesFocus(SystemClock.uptimeMillis())) {
                scheduleFadeIfNeeded();
                postDrawBump();
            }
        } catch (Exception ex) {
            Logger.printException(() -> "AmbientCardLight focus tick failure", ex);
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
                if (light.colorFading) {
                    anyUpdated = true;
                    stillFading |= light.blendColor(now);
                }
                if (light.focusFading) {
                    anyUpdated = true;
                    stillFading |= light.blendFocus(now);
                }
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
            final boolean removedLit = pruneStaleEntries();
            final boolean focusChanged = updateAllStagesFocus(SystemClock.uptimeMillis());
            if (focusChanged) {
                scheduleFadeIfNeeded();
            }
            if (removedLit || focusChanged) {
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
                stage.focusedCard = null;
                stageIterator.remove();
            }
        }

        Iterator<CardLight> cardIterator = cards.values().iterator();
        while (cardIterator.hasNext()) {
            CardLight light = cardIterator.next();
            if (!light.coordinates.patch_isAttached() || isDeactivatedInStage(light)) {
                if (light.hasColor && light.focusAlpha > 0f) {
                    removedLitCard = true;
                }
                if (light.stage != null && light.stage.focusedCard == light) {
                    light.stage.focusedCard = null;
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

    // region Middle-card focus selection.

    private static int getFocusFadeMillis() {
        final int scaled = Math.round(getEffectiveFadeMillis() * FOCUS_FADE_SCALE);
        return clamp(scaled, MIN_FOCUS_FADE_MS, MAX_FOCUS_FADE_MS);
    }

    private static boolean updateAllStagesFocus(long now) {
        if (cards.isEmpty()) {
            return false;
        }
        final boolean centerOnly = getEffectiveTarget() == AmbientTarget.CENTER;
        final int fadeMs = getFocusFadeMillis();
        boolean changed = false;

        if (!centerOnly) {
            for (FeedStage stage : stages.values()) {
                stage.focusedCard = null;
            }
            for (CardLight light : cards.values()) {
                changed |= light.setFocusTarget(1f, now, fadeMs);
            }
            return changed;
        }

        for (FeedStage stage : stages.values()) {
            if (!stage.coordinates.patch_isAttached()) {
                continue;
            }
            changed |= updateStageFocus(stage, now, fadeMs);
        }
        return changed;
    }

    private static boolean updateStageFocus(FeedStage stage, long now, int fadeMs) {
        CardLight chosen = pickCenterCard(stage);
        final boolean newlyFocused = chosen != null && chosen != stage.focusedCard;
        stage.focusedCard = chosen;

        boolean changed = false;
        for (CardLight light : cards.values()) {
            if (light.stage != stage) {
                continue;
            }
            final float target = light == chosen ? 1f : 0f;
            changed |= light.setFocusTarget(target, now, fadeMs);
        }

        if (newlyFocused) {
            chosen.stir();
            wakeSampler(INITIAL_SAMPLE_DELAY_MS);
            if (chosen.isOneCard) {
                OneCardFeedPatch.onCardFocused(chosen.postKey);
            }
        }
        return changed;
    }

    /**
     * Picks the visible card in {@code stage} closest to the middle of the feed. A card that
     * spans the vertical center line always beats one that does not (so tall posts stay lit),
     * midpoint distance breaks ties (such as multi-column grids), and hysteresis prevents
     * flickering when paused right on the gap between two cards.
     */
    @Nullable
    private static CardLight pickCenterCard(FeedStage stage) {
        final long size = stage.coordinates.patch_getSize();
        final float feedWidth = unpackWidth(size);
        final float feedHeight = unpackHeight(size);
        if (feedWidth <= 0f || feedHeight <= 0f) {
            return null;
        }

        final float centerX = feedWidth * 0.5f;
        final float centerY = feedHeight * 0.5f;
        final float hysteresisPx = FOCUS_HYSTERESIS_DP * ComposeUtils.getDensity();

        CardLight current = stage.focusedCard;
        boolean currentValid = false;
        float currentGap = Float.MAX_VALUE;
        float currentTie = Float.MAX_VALUE;

        CardLight best = null;
        float bestGap = Float.MAX_VALUE;
        float bestTie = Float.MAX_VALUE;

        for (CardLight light : cards.values()) {
            if (!light.coordinates.patch_isAttached()
                    || light.isHiddenOrStacked()
                    || isDeactivatedInStage(light)
                    || resolveStage(light) != stage) {
                continue;
            }
            if (!getRelativeRect(stage.coordinates, light.coordinates, SCRATCH_FOCUS_RECT)) {
                continue;
            }
            if (SCRATCH_FOCUS_RECT.bottom <= 0f || SCRATCH_FOCUS_RECT.top >= feedHeight
                    || SCRATCH_FOCUS_RECT.right <= 0f || SCRATCH_FOCUS_RECT.left >= feedWidth) {
                continue;
            }

            final float gap = verticalGapToCenter(SCRATCH_FOCUS_RECT, centerY);
            final float tie = Math.abs(SCRATCH_FOCUS_RECT.centerY() - centerY)
                    + Math.abs(SCRATCH_FOCUS_RECT.centerX() - centerX) * HORIZONTAL_TIE_WEIGHT;

            if (light == current) {
                currentValid = true;
                currentGap = gap;
                currentTie = tie;
            }
            if (isCloserToCenter(gap, tie, bestGap, bestTie)) {
                best = light;
                bestGap = gap;
                bestTie = tie;
            }
        }

        if (best == null || !currentValid || best == current) {
            return best;
        }
        if (shouldSwitchFocus(bestGap, bestTie, currentGap, currentTie, hysteresisPx)) {
            return best;
        }
        return current;
    }

    private static float verticalGapToCenter(RectF rect, float centerY) {
        if (centerY < rect.top) {
            return rect.top - centerY;
        }
        if (centerY > rect.bottom) {
            return centerY - rect.bottom;
        }
        return 0f;
    }

    private static boolean isCloserToCenter(float gapA, float tieA, float gapB, float tieB) {
        if (Math.abs(gapA - gapB) > 0.5f) {
            return gapA < gapB;
        }
        return tieA < tieB;
    }

    private static boolean shouldSwitchFocus(float bestGap, float bestTie,
                                             float currentGap, float currentTie,
                                             float hysteresisPx) {
        if (bestGap == 0f && currentGap == 0f) {
            return bestTie + hysteresisPx < currentTie;
        }
        return bestGap + hysteresisPx < currentGap;
    }

    // endregion

    // region Sampling.

    private static void runSampleTick() {
        sampleScheduled = false;
        if (!isMainResumed) {
            return;
        }

        try {
            final long now = SystemClock.uptimeMillis();
            final boolean removedLit = pruneStaleEntries();
            final boolean focusChanged = updateAllStagesFocus(now);
            if (focusChanged) {
                scheduleFadeIfNeeded();
            }
            if (removedLit || focusChanged) {
                bumpDrawTick();
            }
            if (cards.isEmpty()) {
                return;
            }

            final int sampleMs = getEffectiveSampleMillis();
            final boolean centerOnly = getEffectiveTarget() == AmbientTarget.CENTER;
            Activity activity = getMainActivity();
            Window window = getSampleableWindow(activity);
            if (window == null) {
                wakeSampler(sampleMs);
                return;
            }

            View decorView = window.getDecorView();
            computeVisibleWindowRect(decorView, SCRATCH_WINDOW_RECT);
            if (SCRATCH_WINDOW_RECT.isEmpty()) {
                wakeSampler(sampleMs);
                return;
            }

            List<View> videoViews = collectVisibleVideoViews(decorView);
            long nextDelay = LONGEST_REST_MS;
            int sampled = 0;

            for (CardLight light : new ArrayList<>(cards.values())) {
                if (sampled >= MAX_LIGHTS) {
                    break;
                }
                final long wait = sampleCard(window, light, videoViews, sampleMs, centerOnly, now);
                if (wait >= 0L) {
                    sampled++;
                    nextDelay = Math.min(nextDelay, wait);
                }
            }

            if (sampled == 0) {
                nextDelay = sampleMs;
            }
            wakeSampler(Math.max(sampleMs, Math.min(nextDelay, LONGEST_REST_MS)));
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
     * @return Suggested delay until this card should be checked again, or -1 if skipped.
     */
    private static long sampleCard(Window window, CardLight light, List<View> videoViews,
                                   int sampleMs, boolean centerOnly, long now) {
        if (!light.coordinates.patch_isAttached() || light.isHiddenOrStacked()) {
            return -1L;
        }

        FeedStage stage = resolveStage(light);
        if (stage == null || isStageCovered(stage)) {
            return -1L;
        }
        if (centerOnly && stage.focusedCard != light) {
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
            return sampleMs;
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
                return sampleMs;
            }
            if (now < light.restUntil) {
                return light.restUntil - now;
            }
        }

        LayoutCoordinates media = light.findPrimaryMedia();
        if (media != null) {
            sampleMediaCard(window, light, media, SCRATCH_STAGE_RECT, videoViews, now);
        } else {
            samplePlainCard(window, light, cardRect, visibleCard, videoViews);
        }
        return sampleMs;
    }

    private static void sampleMediaCard(Window window, CardLight light, LayoutCoordinates media,
                                        Rect visibleStage, List<View> videoViews, long now) {
        Rect mediaRect = new Rect();
        if (!getWindowRect(media, mediaRect)) {
            return;
        }

        Rect visibleMedia = new Rect(mediaRect);
        final boolean mediaVisible = visibleMedia.intersect(visibleStage)
                && visibleMedia.width() >= MIN_SAMPLE_PX
                && visibleMedia.height() >= MIN_SAMPLE_PX;
        if (!mediaVisible) {
            if (!light.hasColor) {
                applyFallback(light, getEffectiveColorMode(), now);
                bumpDrawTick();
                scheduleFadeIfNeeded();
            }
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
        if (light.seen != null && light.lastSampleWasMedia && !light.isFallbackGlow
                && visibleMedia.height() < mediaRect.height() * MIN_RESAMPLE_VISIBLE_FRACTION) {
            return;
        }
        copyFromWindow(window, light, visibleMedia, true);
    }

    private static final RectF SCRATCH_SAMPLE_HERO_RECT = new RectF();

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
        copyFromWindow(window, light, resolvePlainSampleRect(light, cardRect, visibleCard), false);
    }

    private static Rect resolvePlainSampleRect(CardLight light, Rect cardRect, Rect visibleCard) {
        if (!light.isOneCard) {
            return visibleCard;
        }
        if (!light.computeOneCardTextRect(cardRect.width(), cardRect.height(), SCRATCH_SAMPLE_HERO_RECT)) {
            return visibleCard;
        }
        // Sample only the framed hero card so surrounding black space and comment cards do not
        // drown out an untagged link preview image (MIN_COLORFUL_FRACTION_TEXT still ignores small flairs).
        Rect heroRect = new Rect(
                cardRect.left + Math.round(SCRATCH_SAMPLE_HERO_RECT.left),
                cardRect.top + Math.round(SCRATCH_SAMPLE_HERO_RECT.top),
                cardRect.left + Math.round(SCRATCH_SAMPLE_HERO_RECT.right),
                cardRect.top + Math.round(SCRATCH_SAMPLE_HERO_RECT.bottom));
        if (heroRect.intersect(visibleCard)
                && heroRect.width() >= MIN_SAMPLE_PX
                && heroRect.height() >= MIN_SAMPLE_PX) {
            return heroRect;
        }
        return visibleCard;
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
                if (!isSampleStillValid(light)) {
                    return;
                }
                try {
                    if (result == PixelCopy.SUCCESS) {
                        light.failedCopies = 0;
                        onSampleReady(light, readPixels(target), isMedia);
                    } else {
                        onSampleFailed(light);
                    }
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight sample apply failure", ex);
                }
            }, MAIN_HANDLER);
        } catch (IllegalArgumentException ignored) {
            light.asking = false;
            onSampleFailed(light);
        }
    }

    private static void onSampleFailed(CardLight light) {
        light.failedCopies++;
        if (!light.hasColor && light.failedCopies >= MAX_FAILED_COPIES_BEFORE_FALLBACK) {
            applyFallback(light, getEffectiveColorMode(), SystemClock.uptimeMillis());
            bumpDrawTick();
            scheduleFadeIfNeeded();
        }
    }

    private static boolean isSampleStillValid(CardLight light) {
        return isMainResumed
                && light.coordinates.patch_isAttached()
                && cards.get(light.coordinates) == light;
    }

    private static void onSampleReady(CardLight light, int[] pixels, boolean isMedia) {
        final long now = SystemClock.uptimeMillis();
        AmbientColorMode mode = getEffectiveColorMode();
        final boolean modeChanged = light.lastSampleWasMedia != isMedia || light.lastColorMode != mode;
        if (!modeChanged && light.seen != null && areSamplesClose(light.seen, pixels)) {
            light.rest(now);
            return;
        }

        light.stir();
        light.seen = pixels;
        light.lastSampleWasMedia = isMedia;
        if (applySample(light, pixels, isMedia, mode, now)) {
            bumpDrawTick();
            scheduleFadeIfNeeded();
        }
    }

    private static boolean applySample(CardLight light, int[] pixels, boolean isMedia,
                                       AmbientColorMode mode, long now) {
        final boolean isDarkTheme = RoundedPostCardsPatch.isDarkTheme();
        final int fallbackGray = getFallbackGray(isDarkTheme);
        Rect kept = trimDarkEdges(pixels);
        light.mediaFillsSample = isMedia && kept != null
                && kept.left == 0 && kept.top == 0
                && kept.right == SAMPLE && kept.bottom == SAMPLE;

        if (mode == AmbientColorMode.SINGLE) {
            ColorPick pick = extractSingleColor(pixels, kept, isMedia, fallbackGray);
            final boolean unchanged = light.hasColor && light.lastColorMode == mode
                    && !light.colorFading && light.singleShown == pick.rgb
                    && light.isFallbackGlow == pick.isFallback;
            light.isFallbackGlow = pick.isFallback;
            if (unchanged) {
                return false;
            }
            light.startSingleFade(pick.rgb, now);
            return true;
        }

        final boolean mostlyBlack = isMostlyBlack(pixels, kept);
        final boolean isFallback = mostlyBlack || !isMedia;
        int[] edgeColors = buildEdgeColors(pixels, kept, isMedia, mostlyBlack, isDarkTheme, fallbackGray);
        light.isFallbackGlow = isFallback;
        light.startEdgeFade(edgeColors, now);
        return true;
    }

    private static void applyFallback(CardLight light, AmbientColorMode mode, long now) {
        final int fallbackGray = getFallbackGray(RoundedPostCardsPatch.isDarkTheme());
        light.isFallbackGlow = true;
        if (mode == AmbientColorMode.SINGLE) {
            light.startSingleFade(fallbackGray, now);
        } else {
            int[] solid = new int[SAMPLE_COUNT];
            Arrays.fill(solid, 0xFF000000 | fallbackGray);
            light.startEdgeFade(solid, now);
        }
    }

    private static int getFallbackGray(boolean isDarkTheme) {
        return isDarkTheme ? FALLBACK_GRAY_DARK_THEME : FALLBACK_GRAY_LIGHT_THEME;
    }

    private static int[] readPixels(Bitmap bitmap) {
        int[] pixels = new int[SAMPLE_COUNT];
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

    // region Color extraction and edge blur.

    private record ColorPick(int rgb, boolean isFallback) {
    }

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

    private static boolean isMostlyBlack(int[] pixels, @Nullable Rect kept) {
        if (kept == null) {
            return true;
        }
        long valueSum = 0L;
        int colorfulCount = 0;
        for (int pixel : pixels) {
            final int r = (pixel >> 16) & 0xFF;
            final int g = (pixel >> 8) & 0xFF;
            final int b = pixel & 0xFF;
            final int max = Math.max(r, Math.max(g, b));
            final int min = Math.min(r, Math.min(g, b));
            valueSum += max;
            if (isColorful(max, max - min)) {
                colorfulCount++;
            }
        }
        final float avgValue = valueSum / (float) pixels.length;
        final float colorfulFraction = colorfulCount / (float) pixels.length;
        return avgValue < MOSTLY_BLACK_AVG_VALUE && colorfulFraction < MIN_COLORFUL_FRACTION_MEDIA;
    }

    private static boolean isColorful(int max, int chroma) {
        return max >= MIN_VISIBLE_VALUE
                && chroma >= MIN_COLORFUL_CHROMA
                && chroma >= max * MIN_COLORFUL_SATURATION;
    }

    /**
     * Picks one cohesive color for the entire card using a smoothed 12-bucket hue histogram so
     * opposing colors (such as blue sky and orange sunset) never average into muddy gray.
     * Falls back to a soft light gray for text-only, dark, or mostly-black samples.
     */
    private static ColorPick extractSingleColor(int[] pixels, @Nullable Rect kept,
                                                boolean isMedia, int fallbackGray) {
        if (kept == null) {
            return new ColorPick(fallbackGray, true);
        }

        float[] bucketWeight = new float[HUE_BUCKETS];
        float[] bucketR = new float[HUE_BUCKETS];
        float[] bucketG = new float[HUE_BUCKETS];
        float[] bucketB = new float[HUE_BUCKETS];

        int totalCount = 0;
        int colorfulCount = 0;
        long sumR = 0L;
        long sumG = 0L;
        long sumB = 0L;

        for (int y = kept.top; y < kept.bottom; y++) {
            final int rowStart = y * SAMPLE;
            for (int x = kept.left; x < kept.right; x++) {
                final int pixel = pixels[rowStart + x];
                final int r = (pixel >> 16) & 0xFF;
                final int g = (pixel >> 8) & 0xFF;
                final int b = pixel & 0xFF;
                sumR += r;
                sumG += g;
                sumB += b;
                totalCount++;

                final int max = Math.max(r, Math.max(g, b));
                final int min = Math.min(r, Math.min(g, b));
                final int chroma = max - min;
                if (!isColorful(max, chroma)) {
                    continue;
                }

                colorfulCount++;
                final float sat = chroma / (float) max;
                final float val = max / 255f;
                final float weight = sat * sat * val;
                final int bucket = hueBucket(r, g, b, max, chroma);
                bucketWeight[bucket] += weight;
                bucketR[bucket] += r * weight;
                bucketG[bucket] += g * weight;
                bucketB[bucket] += b * weight;
            }
        }

        if (totalCount == 0) {
            return new ColorPick(fallbackGray, true);
        }

        final float minFraction = isMedia ? MIN_COLORFUL_FRACTION_MEDIA : MIN_COLORFUL_FRACTION_TEXT;
        // Measure text-only cards against the full sample so a tiny icon in a short post
        // does not override the default light-gray glow.
        final int denominator = isMedia ? totalCount : pixels.length;
        if (colorfulCount >= denominator * minFraction) {
            final int rgb = averageWinningHue(bucketWeight, bucketR, bucketG, bucketB);
            if (rgb >= 0) {
                return new ColorPick(ensureVividBrightness(rgb), false);
            }
        }

        if (!isMedia) {
            return new ColorPick(fallbackGray, true);
        }

        final int avgR = (int) (sumR / totalCount);
        final int avgG = (int) (sumG / totalCount);
        final int avgB = (int) (sumB / totalCount);
        final int avgMax = Math.max(avgR, Math.max(avgG, avgB));
        if (avgMax < MIN_NEUTRAL_VALUE) {
            return new ColorPick(fallbackGray, true);
        }
        return new ColorPick((avgR << 16) | (avgG << 8) | avgB, false);
    }

    private static int hueBucket(int r, int g, int b, int max, int chroma) {
        final float sector;
        if (max == r) {
            sector = ((g - b) / (float) chroma + 6f) % 6f;
        } else if (max == g) {
            sector = (b - r) / (float) chroma + 2f;
        } else {
            sector = (r - g) / (float) chroma + 4f;
        }
        final int bucket = (int) (sector * (HUE_BUCKETS / 6f));
        return ((bucket % HUE_BUCKETS) + HUE_BUCKETS) % HUE_BUCKETS;
    }

    private static int averageWinningHue(float[] weight, float[] r, float[] g, float[] b) {
        int best = -1;
        float bestScore = 0f;
        for (int i = 0; i < HUE_BUCKETS; i++) {
            final int prev = (i + HUE_BUCKETS - 1) % HUE_BUCKETS;
            final int next = (i + 1) % HUE_BUCKETS;
            final float score = weight[i] + 0.5f * (weight[prev] + weight[next]);
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        if (best < 0 || bestScore <= 0f) {
            return -1;
        }
        final int prev = (best + HUE_BUCKETS - 1) % HUE_BUCKETS;
        final int next = (best + 1) % HUE_BUCKETS;
        final int outR = clamp(Math.round((r[best] + 0.5f * (r[prev] + r[next])) / bestScore), 0, 255);
        final int outG = clamp(Math.round((g[best] + 0.5f * (g[prev] + g[next])) / bestScore), 0, 255);
        final int outB = clamp(Math.round((b[best] + 0.5f * (b[prev] + b[next])) / bestScore), 0, 255);
        return (outR << 16) | (outG << 8) | outB;
    }

    /**
     * Gently lifts a dim but genuinely colorful hue (such as deep navy or crimson) so it stays
     * visible against a pure black background without altering its hue or saturation.
     */
    private static int ensureVividBrightness(int rgb) {
        final int r = (rgb >> 16) & 0xFF;
        final int g = (rgb >> 8) & 0xFF;
        final int b = rgb & 0xFF;
        final int max = Math.max(r, Math.max(g, b));
        if (max <= 0 || max >= MIN_VIVID_VALUE) {
            return rgb;
        }
        final float scale = MIN_VIVID_VALUE / (float) max;
        return (Math.min(255, Math.round(r * scale)) << 16)
                | (Math.min(255, Math.round(g * scale)) << 8)
                | Math.min(255, Math.round(b * scale));
    }

    /**
     * Builds an opaque SAMPLE x SAMPLE blurred RGB grid for edge-matching mode.
     */
    private static int[] buildEdgeColors(int[] pixels, @Nullable Rect kept, boolean isMedia,
                                         boolean mostlyBlack, boolean isDarkTheme, int fallbackGray) {
        int[] out = new int[SAMPLE_COUNT];
        if (mostlyBlack || kept == null || (!isMedia && !isDarkTheme)) {
            Arrays.fill(out, 0xFF000000 | fallbackGray);
            return out;
        }

        final int keptWidth = kept.width();
        final int keptHeight = kept.height();
        for (int y = 0; y < SAMPLE; y++) {
            final int srcRow = (kept.top + y * keptHeight / SAMPLE) * SAMPLE;
            final int dstRow = y * SAMPLE;
            for (int x = 0; x < SAMPLE; x++) {
                final int sampleX = kept.left + x * keptWidth / SAMPLE;
                out[dstRow + x] = pixels[srcRow + sampleX];
            }
        }
        for (int pass = 0; pass < 2; pass++) {
            out = boxBlur(out, 2, true);
            out = boxBlur(out, 2, false);
        }

        for (int i = 0; i < out.length; i++) {
            int rgb = out[i] & 0x00FFFFFF;
            if (!isMedia) {
                rgb = liftToMinLuma(rgb, FALLBACK_GRAY_LUMA);
            }
            out[i] = 0xFF000000 | rgb;
        }
        return out;
    }

    private static int liftToMinLuma(int rgb, int minLuma) {
        final int r = (rgb >> 16) & 0xFF;
        final int g = (rgb >> 8) & 0xFF;
        final int b = rgb & 0xFF;
        final int luma = (r * 54 + g * 183 + b * 19) >> 8;
        if (luma >= minLuma) {
            return rgb;
        }
        final int lift = minLuma - luma;
        return (Math.min(255, r + lift) << 16)
                | (Math.min(255, g + lift) << 8)
                | Math.min(255, b + lift);
    }

    private static int[] boxBlur(int[] in, int radius, boolean horizontal) {
        int[] out = new int[in.length];
        final int window = radius * 2 + 1;
        for (int line = 0; line < SAMPLE; line++) {
            for (int i = 0; i < SAMPLE; i++) {
                int r = 0;
                int g = 0;
                int b = 0;
                for (int k = -radius; k <= radius; k++) {
                    final int at = clamp(i + k, 0, SAMPLE - 1);
                    final int pixel = horizontal ? in[line * SAMPLE + at] : in[at * SAMPLE + line];
                    r += (pixel >> 16) & 0xFF;
                    g += (pixel >> 8) & 0xFF;
                    b += pixel & 0xFF;
                }
                final int value = ((r / window) << 16) | ((g / window) << 8) | (b / window);
                if (horizontal) {
                    out[line * SAMPLE + i] = value;
                } else {
                    out[i * SAMPLE + line] = value;
                }
            }
        }
        return out;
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

    private static int averageRgb(int[] pixels) {
        long r = 0L;
        long g = 0L;
        long b = 0L;
        for (int pixel : pixels) {
            r += (pixel >> 16) & 0xFF;
            g += (pixel >> 8) & 0xFF;
            b += pixel & 0xFF;
        }
        final int n = pixels.length;
        return ((int) (r / n) << 16) | ((int) (g / n) << 8) | (int) (b / n);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // endregion

    // region Rounded-rectangle glow drawing.

    private static final float ONE_CARD_FALLBACK_SCALE = 0.72f;
    private static final float ONE_CARD_RIM_WIDTH_DP = 1f;
    private static final float ONE_CARD_SPINE_WIDTH_DP = 1f;
    private static final float ONE_CARD_SPINE_ANCHOR_TOLERANCE_DP = 24f;
    private static final float[] ONE_CARD_RIM_STOPS = { 0f, 0.40f, 0.65f, 1f };
    private static final int[] ONE_CARD_RIM_COLORS = new int[4];
    private static final float[] ONE_CARD_SPINE_STOPS = { 0f, 0.14f, 0.86f, 1f };
    private static final int[] ONE_CARD_SPINE_COLORS = new int[4];
    private static final RectF SCRATCH_HERO_RECT = new RectF();
    private static final Paint ONE_CARD_RIM_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ONE_CARD_SPINE_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ONE_CARD_FILL_PAINT = new Paint(Paint.ANTI_ALIAS_FLAG);

    static {
        ONE_CARD_RIM_PAINT.setStyle(Paint.Style.STROKE);
        ONE_CARD_SPINE_PAINT.setStyle(Paint.Style.STROKE);
        ONE_CARD_FILL_PAINT.setStyle(Paint.Style.FILL);
        ONE_CARD_FILL_PAINT.setColor(0xFF000000);
    }

    private static int getConfiguredStrength() {
        final int percent = SeekBarPreference.clampToRange(Settings.FEED_CARDS_AMBIENT_INTENSITY);
        return Math.round(255f * percent / 100f);
    }

    /**
     * Draws the tight rounded single-color glow (no ambient mist) behind a One Card post's exact
     * media Box or text-only hero card, and leaves its bounds in {@link #SCRATCH_HERO_RECT}.
     *
     * @return True if a hero rect was found and a 1dp glass rim should be drawn after content.
     */
    private static boolean drawOneCardHeroGlow(ContentDrawScope scope, CardLight light) {
        final long size = scope.patch_getSize();
        final float cardWidth = unpackFirst(size);
        final float cardHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (cardWidth <= 0f || cardHeight <= 0f || density <= 0f) {
            return false;
        }

        final boolean isMediaHero;
        LayoutCoordinates media = light.findOneCardMedia();
        if (media != null && getRelativeRect(light.coordinates, media, SCRATCH_HERO_RECT)
                && SCRATCH_HERO_RECT.width() > 0f && SCRATCH_HERO_RECT.height() > 0f) {
            isMediaHero = true;
        } else if (light.computeOneCardTextRect(cardWidth, cardHeight, SCRATCH_HERO_RECT)) {
            isMediaHero = false;
        } else {
            return false;
        }

        final float cornerPx = Math.min(OneCardFeedPatch.HERO_CORNER_DP * density,
                Math.min(SCRATCH_HERO_RECT.width(), SCRATCH_HERO_RECT.height()) * 0.5f);
        final float spreadPx = OneCardFeedPatch.getEffectiveGlowSpreadDp() * density;
        final float scale = light.isFallbackGlow ? ONE_CARD_FALLBACK_SCALE : 1f;
        final int alpha = light.hasColor
                ? Math.round(getConfiguredStrength() * scale * light.colorAlpha * light.focusAlpha)
                : 0;

        OneCardBookSpread.SplitLayout split = OneCardBookSpread.getActiveSplitLayout(light.postKey, cardWidth);
        final float clipRight = split != null ? split.spineX() : cardWidth;
        Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
        final int saved = canvas.save();
        canvas.clipRect(0f, 0f, clipRight, cardHeight);
        try {
            if (alpha > 0 && spreadPx > 0f) {
                drawRoundedOuterGlow(canvas, light, SCRATCH_HERO_RECT, cornerPx, spreadPx, alpha);
            }
            if (!isMediaHero && RoundedPostCardsPatch.isDarkTheme()) {
                canvas.drawRoundRect(SCRATCH_HERO_RECT, cornerPx, cornerPx, ONE_CARD_FILL_PAINT);
            }
        } finally {
            clearGlowPaint();
            canvas.restoreToCount(saved);
        }
        return true;
    }

    /**
     * Draws the Minimal preset's crisp 1dp diagonal glass rim over the hero rect computed by
     * {@link #drawOneCardHeroGlow}.
     */
    private static void drawOneCardGlassRim(ContentDrawScope scope, CardLight light) {
        final float density = ComposeUtils.getDensity();
        if (density <= 0f || SCRATCH_HERO_RECT.width() <= 0f || SCRATCH_HERO_RECT.height() <= 0f) {
            return;
        }
        final float strokePx = ONE_CARD_RIM_WIDTH_DP * density;
        final float half = strokePx * 0.5f;
        final float left = SCRATCH_HERO_RECT.left + half;
        final float top = SCRATCH_HERO_RECT.top + half;
        final float right = SCRATCH_HERO_RECT.right - half;
        final float bottom = SCRATCH_HERO_RECT.bottom - half;
        if (right <= left || bottom <= top) {
            return;
        }

        final boolean isDark = RoundedPostCardsPatch.isDarkTheme();
        final int baseRgb = light.hasColor ? light.singleCurrent : getFallbackGray(isDark);
        final int rimRgb = isDark
                ? CardLight.mixRgb(baseRgb, 0x00FFFFFF, 0.25f)
                : CardLight.mixRgb(baseRgb, 0x00000000, 0.15f);
        final float rimScale = 0.55f + 0.45f * light.focusAlpha;
        final int midNeutral = isDark ? 0x00FFFFFF : 0x00000000;

        ONE_CARD_RIM_COLORS[0] = (Math.round(255f * 0.80f * rimScale) << 24) | rimRgb;
        ONE_CARD_RIM_COLORS[1] = (Math.round(255f * 0.20f * rimScale) << 24) | rimRgb;
        ONE_CARD_RIM_COLORS[2] = (Math.round(255f * 0.06f * rimScale) << 24) | midNeutral;
        ONE_CARD_RIM_COLORS[3] = (Math.round(255f * 0.48f * rimScale) << 24) | rimRgb;

        final float cornerPx = Math.max(0f, Math.min(OneCardFeedPatch.HERO_CORNER_DP * density,
                Math.min(SCRATCH_HERO_RECT.width(), SCRATCH_HERO_RECT.height()) * 0.5f) - half);
        ONE_CARD_RIM_PAINT.setStrokeWidth(strokePx);
        ONE_CARD_RIM_PAINT.setShader(new LinearGradient(
                left, top, right, bottom, ONE_CARD_RIM_COLORS, ONE_CARD_RIM_STOPS, Shader.TileMode.CLAMP));
        try {
            Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
            canvas.drawRoundRect(left, top, right, bottom, cornerPx, cornerPx, ONE_CARD_RIM_PAINT);
        } finally {
            ONE_CARD_RIM_PAINT.setShader(null);
        }
    }

    /**
     * Draws a faint, vertically faded 1dp center hairline separating the two Book-Spread pages.
     */
    private static void drawOneCardBookSpine(ContentDrawScope scope, CardLight light) {
        final long size = scope.patch_getSize();
        final float cardWidth = unpackFirst(size);
        final float cardHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (cardWidth <= 0f || cardHeight <= 0f || density <= 0f) {
            return;
        }
        OneCardBookSpread.SplitLayout split = OneCardBookSpread.getActiveSplitLayout(light.postKey, cardWidth);
        if (split == null) {
            return;
        }

        final float originY = resolveSplitOriginY(light, split, density);
        final float top = Math.max(0f, originY + split.spineTop());
        final float bottom = Math.min(cardHeight, originY + split.spineBottom());
        if (bottom <= top) {
            return;
        }

        final int rgb = RoundedPostCardsPatch.isDarkTheme() ? 0x00FFFFFF : 0x00000000;
        final int mid = 0x18000000 | rgb;
        ONE_CARD_SPINE_COLORS[0] = rgb;
        ONE_CARD_SPINE_COLORS[1] = mid;
        ONE_CARD_SPINE_COLORS[2] = mid;
        ONE_CARD_SPINE_COLORS[3] = rgb;

        final float x = split.spineX();
        ONE_CARD_SPINE_PAINT.setStrokeWidth(ONE_CARD_SPINE_WIDTH_DP * density);
        ONE_CARD_SPINE_PAINT.setShader(new LinearGradient(
                x, top, x, bottom, ONE_CARD_SPINE_COLORS, ONE_CARD_SPINE_STOPS, Shader.TileMode.CLAMP));
        try {
            Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
            canvas.drawLine(x, top, x, bottom, ONE_CARD_SPINE_PAINT);
        } finally {
            ONE_CARD_SPINE_PAINT.setShader(null);
        }
    }

    /**
     * Resolves the post Column's inner top Y inside the outer post Box, anchoring to the actually
     * placed right-pane footer when available so any outer padding stays aligned to the pixel.
     */
    private static float resolveSplitOriginY(CardLight light, OneCardBookSpread.SplitLayout split,
                                             float density) {
        final float fallback = split.topPadPx();
        if (split.footerLocalTop() < 0) {
            return fallback;
        }
        final float tolerancePx = ONE_CARD_SPINE_ANCHOR_TOLERANCE_DP * density;
        final float expectedFooterTop = fallback + split.footerLocalTop();
        final float footerTop = light.computeOneCardFooterTop(
                Math.max(0f, expectedFooterTop - tolerancePx),
                split.spineX() - 4f);
        if (!Float.isNaN(footerTop) && Math.abs(footerTop - expectedFooterTop) <= tolerancePx) {
            return footerTop - split.footerLocalTop();
        }
        return fallback;
    }

    /**
     * Draws up to {@link OneCardTopComment#MAX_COMMENTS} optional top-comment cards in the exact
     * open vertical band between the post's content (plus its ambient glow) and its footer action
     * bar, or inside the right-pane comment band in Book-Spread split mode.
     */
    private static void drawOneCardTopComment(ContentDrawScope scope, CardLight light, boolean hasHero) {
        if (!OneCardFeedPatch.isTopCommentEligiblePost(light.postKey)) {
            return;
        }
        List<OneCardTopComment.TopComment> comments = OneCardTopComment.getCached(light.postKey);
        if (comments.isEmpty()) {
            return;
        }
        final long size = scope.patch_getSize();
        final float cardWidth = unpackFirst(size);
        final float cardHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (cardWidth <= 0f || cardHeight <= 0f || density <= 0f) {
            return;
        }

        final float gapAbovePx = OneCardTopComment.GAP_ABOVE_DP * density;
        final float gapBelowPx = OneCardTopComment.GAP_BELOW_DP * density;
        final float left;
        final float right;
        final float availTop;
        final float availBottom;
        final float clipLeft;

        OneCardBookSpread.SplitLayout split = OneCardBookSpread.getActiveSplitLayout(light.postKey, cardWidth);
        if (split != null) {
            if (split.reservedCommentPx() <= 0) {
                return;
            }
            final float originY = resolveSplitOriginY(light, split, density);
            availTop = originY + split.commentBandTop() + gapAbovePx;
            availBottom = Math.min(cardHeight, originY + split.commentBandBottom() - gapBelowPx);
            left = split.commentLeft();
            right = split.commentRight();
            clipLeft = split.spineX();
        } else {
            float stackedTop = Float.NEGATIVE_INFINITY;
            if (hasHero) {
                final float spreadPx = OneCardFeedPatch.getEffectiveGlowSpreadDp() * density;
                stackedTop = SCRATCH_HERO_RECT.bottom + spreadPx + gapAbovePx;
            }
            final float contentBottom = light.computeOneCardContentBottom();
            if (!Float.isNaN(contentBottom)) {
                stackedTop = Math.max(stackedTop, contentBottom + gapAbovePx);
            }
            final float minFooterTop = Math.max(
                    hasHero ? SCRATCH_HERO_RECT.bottom : 0f,
                    Float.isNaN(contentBottom) ? 0f : contentBottom);
            final float footerTop = light.computeOneCardFooterTop(minFooterTop, Float.NEGATIVE_INFINITY);
            if (Float.isInfinite(stackedTop) || Float.isNaN(footerTop)) {
                return;
            }
            availTop = stackedTop;
            availBottom = Math.min(cardHeight, footerTop - gapBelowPx);
            final float sideMarginPx = OneCardFeedPatch.SIDE_MARGIN_DP * density;
            left = sideMarginPx;
            right = cardWidth - sideMarginPx;
            clipLeft = 0f;
        }

        final boolean isDark = RoundedPostCardsPatch.isDarkTheme();
        final int baseRgb = light.hasColor ? light.singleCurrent : getFallbackGray(isDark);
        final int accentRgb = isDark
                ? CardLight.mixRgb(baseRgb, 0x00FFFFFF, 0.22f)
                : CardLight.mixRgb(baseRgb, 0x00000000, 0.15f);

        Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
        final int saved = canvas.save();
        canvas.clipRect(clipLeft, 0f, cardWidth, cardHeight);
        try {
            OneCardTopComment.drawCards(canvas, left, availTop,
                    right, availBottom, cardWidth, comments, accentRgb, isDark, density);
        } finally {
            canvas.restoreToCount(saved);
        }
    }

    private static void drawOuterGlows(ContentDrawScope scope, FeedStage stage) {
        AmbientArea area = getEffectiveArea();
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

        final float spreadPx = getEffectiveSpreadDp() * density;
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
                if (!light.hasColor || !light.coordinates.patch_isAttached()
                        || light.isHiddenOrStacked()) {
                    continue;
                }
                final float scale = light.isFallbackGlow ? FALLBACK_OUTER_ALPHA_SCALE : 1f;
                final int alpha = Math.round(strength * scale * light.colorAlpha * light.focusAlpha);
                if (alpha <= 0 || resolveStage(light) != stage) {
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
                drawRoundedOuterGlow(canvas, light, SCRATCH_CARD_RECT, cornerPx, spreadPx, alpha);
            }
        } finally {
            clearGlowPaint();
            canvas.restoreToCount(saved);
        }
    }

    private static void drawInnerGlow(ContentDrawScope scope, CardLight light) {
        if (!light.hasColor || !getEffectiveArea().includesInside()) {
            return;
        }

        final long size = scope.patch_getSize();
        final float cardWidth = unpackFirst(size);
        final float cardHeight = unpackSecond(size);
        final float density = ComposeUtils.getDensity();
        if (cardWidth <= 0f || cardHeight <= 0f || density <= 0f) {
            return;
        }

        final float spreadPx = getEffectiveSpreadDp() * density;
        final int strength = getConfiguredStrength();
        final float visibility = light.colorAlpha * light.focusAlpha;
        if (strength <= 0 || spreadPx <= 0f || visibility <= 0f) {
            return;
        }

        Canvas canvas = scope.patch_getCanvas().patch_getNativeCanvas();
        final int saved = canvas.save();
        canvas.clipRect(0f, 0f, cardWidth, cardHeight);
        try {
            LayoutCoordinates media = light.findPrimaryMedia();
            if (media != null && light.lastSampleWasMedia
                    && getRelativeRect(light.coordinates, media, SCRATCH_MEDIA_RECT)) {
                final int alpha = Math.round(strength * INNER_MEDIA_ALPHA_SCALE * visibility);
                if (alpha > 0) {
                    final float mediaCornerPx = light.mediaFillsSample
                            ? Math.min(MEDIA_CORNER_DP * density,
                            Math.min(SCRATCH_MEDIA_RECT.width(), SCRATCH_MEDIA_RECT.height()) * 0.25f)
                            : 0f;
                    drawRoundedOuterGlow(canvas, light, SCRATCH_MEDIA_RECT, mediaCornerPx, spreadPx, alpha);
                }
            } else {
                final int alpha = Math.round(strength * TEXT_INNER_ALPHA_SCALE * visibility);
                if (alpha > 0) {
                    final float cornerPx = RoundedPostCardsPatch.getCornerDp() * density;
                    final float depth = Math.min(spreadPx * 0.5f, TEXT_INNER_MAX_DP * density);
                    drawRoundedInwardGlow(canvas, light, cardWidth, cardHeight, cornerPx, depth, alpha);
                }
            }
        } finally {
            clearGlowPaint();
            canvas.restoreToCount(saved);
        }
    }

    private static final Path SCRATCH_GLOW_CUTOUT_PATH = new Path();

    /**
     * Draws a concentric rounded-rectangle glow around {@code lit} using four radial-gradient
     * corner quadrants centered at the card's actual corner centers and four matching linear
     * edge strips, so the glow matches {@code cornerPx} seamlessly with zero squarish shoulders.
     */
    private static void drawRoundedOuterGlow(Canvas canvas, CardLight light, RectF lit,
                                             float cornerPx, float spreadPx, int alpha) {
        final float maxCorner = Math.min(lit.width(), lit.height()) * 0.5f;
        final float corner = Math.max(0f, Math.min(cornerPx, maxCorner));
        final float outer = corner + spreadPx;
        if (outer <= 0f) {
            return;
        }

        Shader colorShader = prepareGlowPaint(light, lit.left, lit.top, lit.width(), lit.height(), alpha);
        RadialGradient cornerGrad = getOuterCornerGradient(corner / outer);

        final float ix0 = lit.left + corner;
        final float ix1 = lit.right - corner;
        final float iy0 = lit.top + corner;
        final float iy1 = lit.bottom - corner;
        final float ox0 = lit.left - spreadPx;
        final float ox1 = lit.right + spreadPx;
        final float oy0 = lit.top - spreadPx;
        final float oy1 = lit.bottom + spreadPx;

        // Each corner gradient stays opaque from its center out to the card's rounded edge, so clip
        // out the card interior to stop lit quarter-circle wedges showing on uncovered corners.
        final int saved = corner > 0f ? canvas.save() : -1;
        try {
            if (saved >= 0) {
                SCRATCH_GLOW_CUTOUT_PATH.reset();
                SCRATCH_GLOW_CUTOUT_PATH.addRoundRect(lit, corner, corner, Path.Direction.CW);
                canvas.clipOutPath(SCRATCH_GLOW_CUTOUT_PATH);
            }
            drawCorner(canvas, ox0, oy0, ix0, iy0, ix0, iy0, outer, cornerGrad, colorShader);
            drawCorner(canvas, ix1, oy0, ox1, iy0, ix1, iy0, outer, cornerGrad, colorShader);
            drawCorner(canvas, ox0, iy1, ix0, oy1, ix0, iy1, outer, cornerGrad, colorShader);
            drawCorner(canvas, ix1, iy1, ox1, oy1, ix1, iy1, outer, cornerGrad, colorShader);
        } finally {
            if (saved >= 0) {
                canvas.restoreToCount(saved);
            }
        }

        drawEdge(canvas, ix0, oy0, ix1, lit.top, 1f, -spreadPx, 0f, lit.top,
                VERTICAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, ix0, lit.bottom, ix1, oy1, 1f, spreadPx, 0f, lit.bottom,
                VERTICAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, ox0, iy0, lit.left, iy1, -spreadPx, 1f, lit.left, 0f,
                HORIZONTAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, lit.right, iy0, ox1, iy1, spreadPx, 1f, lit.right, 0f,
                HORIZONTAL_EDGE_GRADIENT, colorShader);
    }

    /**
     * Draws a seamless rounded inward vignette from the four edges of a card without media.
     */
    private static void drawRoundedInwardGlow(Canvas canvas, CardLight light, float width, float height,
                                              float cornerPx, float depthPx, int alpha) {
        final float maxRadius = Math.min(width, height) * 0.5f;
        final float depth = Math.min(depthPx, maxRadius);
        if (depth <= 0f) {
            return;
        }
        final float radius = Math.max(Math.min(Math.max(0f, cornerPx), maxRadius), depth);

        Shader colorShader = prepareGlowPaint(light, 0f, 0f, width, height, alpha);
        RadialGradient cornerGrad = getInnerCornerGradient((radius - depth) / radius);

        final float rx1 = width - radius;
        final float ry1 = height - radius;

        drawCorner(canvas, 0f, 0f, radius, radius, radius, radius, radius, cornerGrad, colorShader);
        drawCorner(canvas, rx1, 0f, width, radius, rx1, radius, radius, cornerGrad, colorShader);
        drawCorner(canvas, 0f, ry1, radius, height, radius, ry1, radius, cornerGrad, colorShader);
        drawCorner(canvas, rx1, ry1, width, height, rx1, ry1, radius, cornerGrad, colorShader);

        drawEdge(canvas, radius, 0f, rx1, depth, 1f, depth, 0f, 0f,
                VERTICAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, radius, height - depth, rx1, height, 1f, -depth, 0f, height,
                VERTICAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, 0f, radius, depth, ry1, depth, 1f, 0f, 0f,
                HORIZONTAL_EDGE_GRADIENT, colorShader);
        drawEdge(canvas, width - depth, radius, width, ry1, -depth, 1f, width, 0f,
                HORIZONTAL_EDGE_GRADIENT, colorShader);
    }

    @Nullable
    private static Shader prepareGlowPaint(CardLight light, float left, float top,
                                           float width, float height, int alpha) {
        GLOW_PAINT.setAlpha(clamp(alpha, 0, 255));
        if (light.lastColorMode == AmbientColorMode.EDGE && light.edgeBitmap != null) {
            GLOW_PAINT.setColorFilter(null);
            BitmapShader shader = new BitmapShader(light.edgeBitmap,
                    Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                shader.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            }
            COLOR_MATRIX.setScale(width / SAMPLE, height / SAMPLE);
            COLOR_MATRIX.postTranslate(left, top);
            shader.setLocalMatrix(COLOR_MATRIX);
            return shader;
        }
        GLOW_PAINT.setColorFilter(getTintFilter(light.singleCurrent));
        return null;
    }

    private static void clearGlowPaint() {
        GLOW_PAINT.setShader(null);
        GLOW_PAINT.setColorFilter(null);
    }

    private static void drawCorner(Canvas canvas, float left, float top, float right, float bottom,
                                   float cx, float cy, float radius,
                                   Shader alphaShader, @Nullable Shader colorShader) {
        if (right <= left || bottom <= top) {
            return;
        }
        GRAD_MATRIX.setScale(radius, radius);
        GRAD_MATRIX.postTranslate(cx, cy);
        drawShaderRect(canvas, left, top, right, bottom, alphaShader, colorShader);
    }

    private static void drawEdge(Canvas canvas, float left, float top, float right, float bottom,
                                 float scaleX, float scaleY, float translateX, float translateY,
                                 Shader alphaShader, @Nullable Shader colorShader) {
        if (right <= left || bottom <= top) {
            return;
        }
        GRAD_MATRIX.setScale(scaleX, scaleY);
        GRAD_MATRIX.postTranslate(translateX, translateY);
        drawShaderRect(canvas, left, top, right, bottom, alphaShader, colorShader);
    }

    private static void drawShaderRect(Canvas canvas, float left, float top, float right, float bottom,
                                       Shader alphaShader, @Nullable Shader colorShader) {
        alphaShader.setLocalMatrix(GRAD_MATRIX);
        if (colorShader != null) {
            GLOW_PAINT.setShader(new ComposeShader(colorShader, alphaShader, PorterDuff.Mode.DST_IN));
        } else {
            GLOW_PAINT.setShader(alphaShader);
        }
        canvas.drawRect(left, top, right, bottom, GLOW_PAINT);
    }

    private static ColorFilter getTintFilter(int rgb) {
        final int masked = rgb & 0x00FFFFFF;
        if (cachedTintFilter == null || cachedTintRgb != masked) {
            cachedTintRgb = masked;
            cachedTintFilter = new PorterDuffColorFilter(0xFF000000 | masked, PorterDuff.Mode.SRC_IN);
        }
        return cachedTintFilter;
    }

    private static LinearGradient buildUnitEdgeGradient(boolean horizontal) {
        int[] colors = new int[FALLOFF_STEPS + 1];
        float[] stops = new float[FALLOFF_STEPS + 1];
        for (int k = 0; k <= FALLOFF_STEPS; k++) {
            final float t = k / (float) FALLOFF_STEPS;
            final float falloff = 1f - t;
            stops[k] = t;
            colors[k] = (Math.round(255f * falloff * falloff) << 24) | 0x00FFFFFF;
        }
        return new LinearGradient(0f, 0f, horizontal ? 1f : 0f, horizontal ? 0f : 1f,
                colors, stops, Shader.TileMode.CLAMP);
    }

    private static RadialGradient getOuterCornerGradient(float cornerRatio) {
        return getCachedCornerGradient(outerCornerGradients, cornerRatio, false);
    }

    private static RadialGradient getInnerCornerGradient(float innerRatio) {
        return getCachedCornerGradient(innerCornerGradients, innerRatio, true);
    }

    private static RadialGradient getCachedCornerGradient(Map<Integer, RadialGradient> cache,
                                                          float ratio, boolean inward) {
        final int key = clamp(Math.round(ratio * RATIO_SCALE), 0, MAX_RATIO_KEY);
        RadialGradient cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        if (cache.size() >= MAX_CACHED_GRADIENTS) {
            cache.clear();
        }
        final float start = key / (float) RATIO_SCALE;
        final int offset = key > 0 ? 1 : 0;
        int[] colors = new int[FALLOFF_STEPS + 1 + offset];
        float[] stops = new float[FALLOFF_STEPS + 1 + offset];
        if (offset == 1) {
            stops[0] = 0f;
            colors[0] = inward ? 0x00FFFFFF : 0xFFFFFFFF;
        }
        for (int k = 0; k <= FALLOFF_STEPS; k++) {
            final float t = k / (float) FALLOFF_STEPS;
            final float curve = inward ? t : (1f - t);
            stops[offset + k] = k == FALLOFF_STEPS ? 1f : start + (1f - start) * t;
            colors[offset + k] = (Math.round(255f * curve * curve) << 24) | 0x00FFFFFF;
        }
        RadialGradient created = new RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP);
        cache.put(key, created);
        return created;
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
        final boolean isOneCard;
        @Nullable
        final String postKey;
        @Nullable
        CardLight light;

        CardHandle(@Nullable StackedCard stackedCard, boolean isOneCard, @Nullable String postKey) {
            this.stackedCard = stackedCard;
            this.isOneCard = isOneCard;
            this.postKey = postKey;
        }
    }

    private static final class FeedStage {
        final LayoutCoordinates coordinates;
        @Nullable
        LayoutCoordinates parent;
        @Nullable
        CardLight focusedCard;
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
        boolean isOneCard;
        @Nullable
        String postKey;
        private final List<LayoutCoordinates> mediaNodes = new ArrayList<>(1);
        private final List<LayoutCoordinates> oneCardMediaNodes = new ArrayList<>(1);
        private final List<LayoutCoordinates> oneCardTextNodes = new ArrayList<>(2);
        private final List<LayoutCoordinates> oneCardContentNodes = new ArrayList<>(2);
        private final List<LayoutCoordinates> oneCardFooterNodes = new ArrayList<>(1);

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
        int failedCopies;
        long restUntil;
        boolean hasVideo;
        boolean lastSampleWasMedia;
        boolean mediaFillsSample;
        boolean isFallbackGlow;
        boolean asking;

        @Nullable
        AmbientColorMode lastColorMode;
        boolean hasColor;
        float colorAlpha;
        private float colorAlphaFrom;
        private long colorFadeStartMs;
        private int colorFadeDurationMs;
        boolean colorFading;

        int singleCurrent;
        private int singleBefore;
        int singleShown;

        @Nullable
        private Bitmap copy;
        @Nullable
        int[] seen;
        @Nullable
        Bitmap edgeBitmap;
        @Nullable
        private int[] edgeBefore;
        @Nullable
        private int[] edgeShown;
        @Nullable
        private int[] edgeCurrent;

        float focusAlpha;
        private float focusFrom;
        private float focusTo;
        private long focusStartMs;
        private int focusDurationMs;
        boolean focusFading;

        CardLight(LayoutCoordinates coordinates, long now, boolean initiallyFocused) {
            this.coordinates = coordinates;
            this.createdAtMs = now;
            this.lastPositionMs = now;
            this.focusAlpha = initiallyFocused ? 1f : 0f;
            this.focusTo = this.focusAlpha;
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

        boolean addOneCardNode(LayoutCoordinates node, int role) {
            List<LayoutCoordinates> target = switch (role) {
                case ONE_CARD_ROLE_MEDIA -> oneCardMediaNodes;
                case ONE_CARD_ROLE_TEXT -> oneCardTextNodes;
                case ONE_CARD_ROLE_CONTENT -> oneCardContentNodes;
                default -> oneCardFooterNodes;
            };
            for (int i = 0; i < target.size(); i++) {
                if (target.get(i) == node) {
                    return false;
                }
            }
            target.add(node);
            if (role == ONE_CARD_ROLE_MEDIA) {
                stir();
            }
            return true;
        }

        void pruneDetachedMedia() {
            pruneDetached(mediaNodes);
            pruneDetached(oneCardMediaNodes);
            pruneDetached(oneCardTextNodes);
            pruneDetached(oneCardContentNodes);
            pruneDetached(oneCardFooterNodes);
        }

        private static void pruneDetached(List<LayoutCoordinates> nodes) {
            for (int i = nodes.size() - 1; i >= 0; i--) {
                if (!nodes.get(i).patch_isAttached()) {
                    nodes.remove(i);
                }
            }
        }

        @Nullable
        LayoutCoordinates findOneCardMedia() {
            return findLargestNode(oneCardMediaNodes, 1f);
        }

        float computeOneCardContentBottom() {
            float maxBottom = Float.NEGATIVE_INFINITY;
            for (int i = oneCardContentNodes.size() - 1; i >= 0; i--) {
                LayoutCoordinates node = oneCardContentNodes.get(i);
                if (!node.patch_isAttached()) {
                    oneCardContentNodes.remove(i);
                    continue;
                }
                if (getRelativeRect(coordinates, node, SCRATCH_MEDIA_RECT)
                        && SCRATCH_MEDIA_RECT.height() > 0f) {
                    maxBottom = Math.max(maxBottom, SCRATCH_MEDIA_RECT.bottom);
                }
            }
            return Float.isInfinite(maxBottom) ? Float.NaN : maxBottom;
        }

        float computeOneCardFooterTop(float minValidTop, float minValidLeft) {
            float minTop = Float.POSITIVE_INFINITY;
            for (int i = oneCardFooterNodes.size() - 1; i >= 0; i--) {
                LayoutCoordinates node = oneCardFooterNodes.get(i);
                if (!node.patch_isAttached()) {
                    oneCardFooterNodes.remove(i);
                    continue;
                }
                if (getRelativeRect(coordinates, node, SCRATCH_MEDIA_RECT)
                        && SCRATCH_MEDIA_RECT.height() > 0f
                        && SCRATCH_MEDIA_RECT.top >= minValidTop
                        && SCRATCH_MEDIA_RECT.left >= minValidLeft) {
                    minTop = Math.min(minTop, SCRATCH_MEDIA_RECT.top);
                }
            }
            return Float.isInfinite(minTop) ? Float.NaN : minTop;
        }

        boolean computeOneCardTextRect(float cardWidth, float cardHeight, RectF out) {
            if (oneCardTextNodes.isEmpty()) {
                return false;
            }
            float minLeft = Float.POSITIVE_INFINITY;
            float maxRight = Float.NEGATIVE_INFINITY;
            float minTop = Float.POSITIVE_INFINITY;
            float maxBottom = Float.NEGATIVE_INFINITY;
            for (int i = oneCardTextNodes.size() - 1; i >= 0; i--) {
                LayoutCoordinates node = oneCardTextNodes.get(i);
                if (!node.patch_isAttached()) {
                    oneCardTextNodes.remove(i);
                    continue;
                }
                if (getRelativeRect(coordinates, node, SCRATCH_MEDIA_RECT)
                        && SCRATCH_MEDIA_RECT.width() > 0f
                        && SCRATCH_MEDIA_RECT.height() > 0f) {
                    minLeft = Math.min(minLeft, SCRATCH_MEDIA_RECT.left);
                    maxRight = Math.max(maxRight, SCRATCH_MEDIA_RECT.right);
                    minTop = Math.min(minTop, SCRATCH_MEDIA_RECT.top);
                    maxBottom = Math.max(maxBottom, SCRATCH_MEDIA_RECT.bottom);
                }
            }
            if (minLeft >= maxRight || minTop >= maxBottom) {
                return false;
            }
            out.set(Math.max(0f, minLeft), Math.max(0f, minTop),
                    Math.min(cardWidth, maxRight), Math.min(cardHeight, maxBottom));
            return out.width() > 0f && out.height() > 0f;
        }

        @Nullable
        LayoutCoordinates findPrimaryMedia() {
            final float minPx = MIN_MEDIA_DP * ComposeUtils.getDensity();
            if (isOneCard) {
                LayoutCoordinates hero = findLargestNode(oneCardMediaNodes, minPx);
                if (hero != null) {
                    return hero;
                }
            }
            return findLargestNode(mediaNodes, minPx);
        }

        @Nullable
        private static LayoutCoordinates findLargestNode(List<LayoutCoordinates> nodes, float minPx) {
            if (nodes.isEmpty()) {
                return null;
            }
            LayoutCoordinates best = null;
            long bestArea = 0L;
            for (int i = nodes.size() - 1; i >= 0; i--) {
                LayoutCoordinates candidate = nodes.get(i);
                if (!candidate.patch_isAttached()) {
                    nodes.remove(i);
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
            final int sampleMs = getEffectiveSampleMillis();
            final long wait = (long) sampleMs << Math.min(unchangedCount - STEADY_SAMPLES + 1, 8);
            // Keep checking a still-loading media card at least once a second so it switches from
            // fallback gray to its real photo color promptly once decoded.
            final boolean waitingForMedia = !hasColor || (lastSampleWasMedia && isFallbackGlow);
            final long maxRest = waitingForMedia ? Math.max(sampleMs, UNLIT_MAX_REST_MS) : LONGEST_REST_MS;
            restUntil = now + Math.min(wait, maxRest);
        }

        void startSingleFade(int targetRgb, long now) {
            final int masked = targetRgb & 0x00FFFFFF;
            if (!hasColor) {
                // Fade the first glow in from transparent in its own color, never from black.
                singleBefore = masked;
                singleCurrent = masked;
                colorAlphaFrom = 0f;
                hasColor = true;
            } else {
                if (lastColorMode == AmbientColorMode.EDGE && edgeCurrent != null) {
                    singleCurrent = averageRgb(edgeCurrent);
                }
                singleBefore = singleCurrent;
                colorAlphaFrom = colorAlpha;
            }
            lastColorMode = AmbientColorMode.SINGLE;
            singleShown = masked;
            colorFadeStartMs = now;
            colorFadeDurationMs = getEffectiveFadeMillis();
            colorFading = true;
            blendColor(now);
        }

        void startEdgeFade(int[] target, long now) {
            final boolean wasEdge = lastColorMode == AmbientColorMode.EDGE;
            if (edgeBitmap == null || edgeBefore == null || edgeShown == null || edgeCurrent == null) {
                edgeBitmap = Bitmap.createBitmap(SAMPLE, SAMPLE, Bitmap.Config.ARGB_8888);
                edgeBefore = new int[SAMPLE_COUNT];
                edgeShown = new int[SAMPLE_COUNT];
                edgeCurrent = new int[SAMPLE_COUNT];
                if (hasColor) {
                    Arrays.fill(edgeCurrent, 0xFF000000 | singleCurrent);
                } else {
                    System.arraycopy(target, 0, edgeCurrent, 0, SAMPLE_COUNT);
                }
            } else if (!wasEdge && hasColor) {
                Arrays.fill(edgeCurrent, 0xFF000000 | singleCurrent);
            }
            lastColorMode = AmbientColorMode.EDGE;
            colorAlphaFrom = hasColor ? colorAlpha : 0f;
            hasColor = true;
            System.arraycopy(edgeCurrent, 0, edgeBefore, 0, SAMPLE_COUNT);
            System.arraycopy(target, 0, edgeShown, 0, SAMPLE_COUNT);
            singleCurrent = averageRgb(edgeCurrent);
            colorFadeStartMs = now;
            colorFadeDurationMs = getEffectiveFadeMillis();
            colorFading = true;
            blendColor(now);
        }

        boolean blendColor(long now) {
            if (!colorFading || !hasColor) {
                colorFading = false;
                return false;
            }
            final float progress = colorFadeDurationMs <= 0
                    ? 1f
                    : Math.min(1f, Math.max(0f, (now - colorFadeStartMs) / (float) colorFadeDurationMs));
            colorAlpha = colorAlphaFrom + (1f - colorAlphaFrom) * progress;

            if (lastColorMode == AmbientColorMode.EDGE
                    && edgeBitmap != null && edgeBefore != null && edgeShown != null && edgeCurrent != null) {
                for (int i = 0; i < SAMPLE_COUNT; i++) {
                    edgeCurrent[i] = 0xFF000000 | mixRgb(edgeBefore[i], edgeShown[i], progress);
                }
                edgeBitmap.setPixels(edgeCurrent, 0, SAMPLE, 0, 0, SAMPLE, SAMPLE);
                if (progress >= 1f) {
                    singleCurrent = averageRgb(edgeCurrent);
                }
            } else {
                singleCurrent = mixRgb(singleBefore, singleShown, progress);
            }

            if (progress >= 1f) {
                colorFading = false;
            }
            return colorFading;
        }

        boolean setFocusTarget(float target, long now, int durationMs) {
            if (Math.abs(focusTo - target) < 0.001f) {
                return false;
            }
            focusFrom = focusAlpha;
            focusTo = target;
            final float remaining = Math.abs(target - focusFrom);
            if (remaining < 0.005f || durationMs <= 0) {
                focusAlpha = target;
                focusFading = false;
                return true;
            }
            focusStartMs = now;
            focusDurationMs = Math.max(1, Math.round(durationMs * remaining));
            focusFading = true;
            return true;
        }

        boolean blendFocus(long now) {
            if (!focusFading) {
                return false;
            }
            final float progress = focusDurationMs <= 0
                    ? 1f
                    : Math.min(1f, Math.max(0f, (now - focusStartMs) / (float) focusDurationMs));
            focusAlpha = focusFrom + (focusTo - focusFrom) * progress;
            if (progress >= 1f) {
                focusAlpha = focusTo;
                focusFading = false;
            }
            return focusFading;
        }

        private static int mixRgb(int from, int to, float progress) {
            final int r = mixChannel((from >> 16) & 0xFF, (to >> 16) & 0xFF, progress);
            final int g = mixChannel((from >> 8) & 0xFF, (to >> 8) & 0xFF, progress);
            final int b = mixChannel(from & 0xFF, to & 0xFF, progress);
            return (r << 16) | (g << 8) | b;
        }

        private static int mixChannel(int a, int b, float progress) {
            return Math.round(a + (b - a) * progress);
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
                    if (stage.focusedCard == null
                            && getEffectiveTarget() == AmbientTarget.CENTER
                            && !cards.isEmpty()) {
                        scheduleFocusUpdate();
                    }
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
                final boolean centerOnly = getEffectiveTarget() == AmbientTarget.CENTER;
                CardLight light = cards.get(coordinates);
                boolean isNew = light == null;
                if (!isNew && handle.postKey != null && !handle.postKey.equals(light.postKey)) {
                    // One Card jumps can reuse a LayoutNode at the exact same Y offset for a new post.
                    if (light.stage != null && light.stage.focusedCard == light) {
                        light.stage.focusedCard = null;
                    }
                    light = null;
                    isNew = true;
                    postDrawBump();
                }
                if (isNew) {
                    light = new CardLight(coordinates, now, !centerOnly);
                    cards.put(coordinates, light);
                }
                light.stackedCard = handle.stackedCard;
                light.isOneCard = handle.isOneCard;
                light.postKey = handle.postKey;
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
                        if (stage.focusedCard == light) {
                            stage.focusedCard = null;
                        }
                        light = new CardLight(coordinates, now, !centerOnly);
                        light.stage = stage;
                        light.stackedCard = handle.stackedCard;
                        light.isOneCard = handle.isOneCard;
                        light.postKey = handle.postKey;
                        cards.put(coordinates, light);
                        handle.light = light;
                        isNew = true;
                        postDrawBump();
                    }

                    light.lastPositionFrame = stage.frameSeq;
                    final long size = coordinates.patch_getSize();
                    final int width = unpackWidth(size);
                    final int height = unpackHeight(size);

                    final float prevRelY = light.lastRelY;
                    final int prevWidth = light.lastWidth;
                    final int prevHeight = light.lastHeight;
                    final boolean moved = Float.isNaN(prevRelY)
                            || Math.abs(relX - light.lastRelX) >= MIN_POSITION_DELTA_PX
                            || Math.abs(relY - prevRelY) >= MIN_POSITION_DELTA_PX
                            || width != prevWidth
                            || height != prevHeight;
                    if (moved) {
                        light.lastRelX = relX;
                        light.lastRelY = relY;
                        light.lastWidth = width;
                        light.lastHeight = height;
                        stage.scrolledThisFrame = true;
                        light.stir();
                        markScrollDirty();
                        if (handle.isOneCard) {
                            if (!isNew && !Float.isNaN(prevRelY)
                                    && width == prevWidth && height == prevHeight
                                    && stage.focusedCard == light) {
                                OneCardFeedPatch.onCardScrolled(relY - prevRelY);
                            }
                            OneCardFeedPatch.onCardPositioned();
                        }
                        if (centerOnly) {
                            scheduleFocusUpdate();
                            if (stage.focusedCard == light) {
                                wakeSampler(getEffectiveSampleMillis());
                            }
                        } else {
                            wakeSampler(isNew ? INITIAL_SAMPLE_DELAY_MS
                                    : getEffectiveSampleMillis());
                        }
                    }
                } else if (isNew) {
                    if (centerOnly) {
                        scheduleFocusUpdate();
                    }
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
            CardLight light = handle.light;
            boolean drawOneCardRim = false;
            try {
                readDrawTick();
                if (light != null) {
                    light.lastDrawTick = drawTick;
                    if (light.isOneCard) {
                        drawOneCardRim = drawOneCardHeroGlow(scope, light);
                    } else {
                        drawInnerGlow(scope, light);
                    }
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight CardInnerDraw failure", ex);
            }

            scope.patch_drawContent();

            if (drawOneCardRim) {
                try {
                    drawOneCardGlassRim(scope, light);
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight CardInnerDraw rim failure", ex);
                }
            }
            if (light != null && light.isOneCard) {
                try {
                    drawOneCardBookSpine(scope, light);
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight CardInnerDraw spine failure", ex);
                }
                try {
                    drawOneCardTopComment(scope, light, drawOneCardRim);
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight CardInnerDraw comment failure", ex);
                }
            }
            return null;
        }
    }

    private static final class OneCardHeroCallback implements Function1<LayoutCoordinates, Object> {
        private static final OneCardHeroCallback MEDIA = new OneCardHeroCallback(ONE_CARD_ROLE_MEDIA);
        private static final OneCardHeroCallback TEXT = new OneCardHeroCallback(ONE_CARD_ROLE_TEXT);
        private static final OneCardHeroCallback CONTENT = new OneCardHeroCallback(ONE_CARD_ROLE_CONTENT);
        private static final OneCardHeroCallback FOOTER = new OneCardHeroCallback(ONE_CARD_ROLE_FOOTER);

        private final int role;

        private OneCardHeroCallback(int role) {
            this.role = role;
        }

        @Override
        public Object invoke(LayoutCoordinates coordinates) {
            try {
                if (!coordinates.patch_isAttached() || cards.isEmpty()) {
                    return null;
                }
                CardLight owner = findOwningCard(coordinates);
                if (owner != null && owner.addOneCardNode(coordinates, role)) {
                    postDrawBump();
                    if (role == ONE_CARD_ROLE_MEDIA || role == ONE_CARD_ROLE_TEXT) {
                        wakeSampler(INITIAL_SAMPLE_DELAY_MS);
                    }
                }
            } catch (Exception ex) {
                Logger.printException(() -> "AmbientCardLight OneCardHeroCallback failure", ex);
            }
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
                try {
                    refreshForSettings();
                } catch (Exception ex) {
                    Logger.printException(() -> "AmbientCardLight onActivityResumed failure", ex);
                }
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
