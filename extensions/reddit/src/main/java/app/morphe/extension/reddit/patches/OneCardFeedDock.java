/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.reddit.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;

import com.reddit.typeahead.TypeaheadResultsScreen;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.ui.Dim;

/**
 * Floating bare {@code ‹ Prev  • ━ •  Next ›} dock for {@link OneCardFeedPatch}, matching the
 * Minimal preset. Sits above the bottom navigation bar and passes all touches outside the dock
 * straight through to the feed below.
 */
final class OneCardFeedDock {

    private static final int FRAME_CONTAINER_ID = ResourceUtils.getIdentifier(ResourceType.ID, "frame_container");
    private static final String OVERLAY_TAG = "morphe_one_card_feed_dock";

    private static final int MAX_VISIBLE_DOTS = 7;
    private static final float DISABLED_ALPHA = 0.24f;
    private static final float RIPPLE_ALPHA = 0.16f;
    private static final float INACTIVE_DOT_ALPHA = 0.28f;
    private static final float COUNTER_ALPHA = 0.50f;
    private static final int DEFAULT_DARK_ACCENT = 0xFFE1E4EB;
    private static final int DEFAULT_LIGHT_ACCENT = 0xFF22242A;

    private static boolean isResumed;
    private static boolean isSearchScreenShown;
    private static WeakReference<Overlay> overlayRef = new WeakReference<>(null);
    private static final List<WeakReference<View>> postDetailPagerViews = new ArrayList<>();

    private static int currentIndex;
    private static int totalCount;
    private static int feedLeftInWindowPx = -1;
    private static int feedWidthPx;
    @ColorInt
    private static int accentColor = DEFAULT_DARK_ACCENT;
    private static boolean hasCustomAccent;

    private OneCardFeedDock() {
    }

    static void onMainActivityResumed(Activity activity) {
        isResumed = true;

        ViewGroup container = activity.findViewById(FRAME_CONTAINER_ID);
        if (container == null) {
            Logger.printDebug(() -> "OneCardFeedDock: no frame container");
            return;
        }

        Overlay overlay = container.findViewWithTag(OVERLAY_TAG);
        if (overlay == null) {
            overlay = new Overlay(activity);
            container.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            overlay.bringToFront();
        }

        overlayRef = new WeakReference<>(overlay);
        overlay.applyTheme(activity);
        overlay.updateLayout(false);
        overlay.renderState(currentIndex, totalCount, getEffectiveAccent(overlay.isDark));
        updateVisibility();
    }

    static void onMainActivityPaused() {
        isResumed = false;
        updateVisibility();
    }

    static void onPostDetailPagerViewCreated(View view) {
        postDetailPagerViews.add(new WeakReference<>(view));
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                try {
                    updateVisibility();
                } catch (Exception ex) {
                    Logger.printException(() -> "OneCardFeedDock attach failure", ex);
                }
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                try {
                    updateVisibility();
                } catch (Exception ex) {
                    Logger.printException(() -> "OneCardFeedDock detach failure", ex);
                }
            }
        });
        updateVisibility();
    }

    static void onScreenAttachChanged(Object screen, boolean attached) {
        if (!(screen instanceof TypeaheadResultsScreen)) {
            return;
        }
        isSearchScreenShown = attached;
        if (attached) {
            OneCardFeedPatch.setNavBarHidden(false);
        }
        updateVisibility();
    }

    static boolean isSearchScreenShown() {
        return isSearchScreenShown;
    }

    static void onNavBarVisibilityChanged() {
        Overlay overlay = overlayRef.get();
        if (overlay != null) {
            overlay.updateLayout(false, true);
        }
    }

    static boolean isPostDetailPagerShown() {
        boolean shown = false;
        for (Iterator<WeakReference<View>> iterator = postDetailPagerViews.iterator(); iterator.hasNext(); ) {
            View view = iterator.next().get();
            if (view == null) {
                iterator.remove();
            } else if (view.isAttachedToWindow()) {
                shown = true;
            }
        }
        return shown;
    }

    static void onFeedHorizontalBoundsChanged(int leftInWindowPx, int widthPx) {
        if (feedLeftInWindowPx == leftInWindowPx && feedWidthPx == widthPx) {
            return;
        }
        feedLeftInWindowPx = leftInWindowPx;
        feedWidthPx = widthPx;
        Overlay overlay = overlayRef.get();
        if (overlay != null) {
            overlay.post(() -> {
                try {
                    overlay.updateLayout(false);
                } catch (Exception ex) {
                    Logger.printException(() -> "OneCardFeedDock bounds update failure", ex);
                }
            });
        }
    }

    static void setPosition(int index, int total) {
        if (currentIndex == index && totalCount == total) {
            return;
        }
        currentIndex = index;
        totalCount = total;
        Overlay overlay = overlayRef.get();
        if (overlay != null) {
            overlay.renderState(index, total, getEffectiveAccent(overlay.isDark));
        }
    }

    static void setAccentColor(@ColorInt int argb) {
        if (hasCustomAccent && accentColor == argb) {
            return;
        }
        accentColor = argb;
        hasCustomAccent = true;
        Overlay overlay = overlayRef.get();
        if (overlay != null) {
            overlay.renderState(currentIndex, totalCount, argb);
        }
    }

    static void updateVisibility() {
        Overlay overlay = overlayRef.get();
        if (overlay == null) {
            return;
        }
        final boolean show = isResumed
                && !isPostDetailPagerShown()
                && !isSearchScreenShown
                && OneCardFeedPatch.hasActiveOneCardFeed();
        final int target = show ? View.VISIBLE : View.GONE;
        if (overlay.dockBar.getVisibility() != target) {
            overlay.dockBar.setVisibility(target);
        }
        overlay.syncBottomScrimVisibility();
    }

    @ColorInt
    private static int getEffectiveAccent(boolean isDark) {
        if (hasCustomAccent) {
            return accentColor;
        }
        return isDark ? DEFAULT_DARK_ACCENT : DEFAULT_LIGHT_ACCENT;
    }

    /**
     * Computes the sliding-window start index and visible dot count for {@code total} items.
     * Returns {@code (start << 16) | count}.
     */
    static int computeDotWindow(int index, int total, int maxDots) {
        if (total <= 0 || maxDots <= 0) {
            return 0;
        }
        final int count = Math.min(total, maxDots);
        final int clamped = Math.max(0, Math.min(index, total - 1));
        final int half = count / 2;
        final int start = Math.max(0, Math.min(clamped - half, total - count));
        return (start << 16) | count;
    }

    @ColorInt
    private static int withAlpha(@ColorInt int color, float alpha) {
        return Color.argb(Math.round(255f * alpha),
                Color.red(color), Color.green(color), Color.blue(color));
    }

    @ColorInt
    private static int getThemeColor(Context context, int attribute, @ColorInt int defaultColor) {
        TypedValue value = new TypedValue();
        if (!context.getTheme().resolveAttribute(attribute, value, true)) {
            return defaultColor;
        }
        if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return value.data;
        }
        return value.resourceId != 0 ? context.getColor(value.resourceId) : defaultColor;
    }

    private static final class Overlay extends FrameLayout {
        final FrameLayout dockBar;
        private final View bottomScrim;
        private final StepButton prevButton;
        private final StepButton nextButton;
        private final ProgressDotsView dotsView;
        private final TextView counterView;
        private final Rect dockRect = new Rect();
        private final int[] windowLocation = new int[2];
        private boolean touchingDock;
        boolean isDark = true;

        Overlay(Context context) {
            super(context);
            setTag(OVERLAY_TAG);

            // Covers the thin gesture-bar strip below dockBar while the bottom nav bar is hidden
            // so the next post can never peek through. Touches still pass straight through it.
            bottomScrim = new View(context);
            bottomScrim.setVisibility(GONE);
            addView(bottomScrim, new LayoutParams(
                    LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM));

            dockBar = new FrameLayout(context);
            dockBar.setPadding(Dim.dp8, 0, Dim.dp8, 0);
            dockBar.setClickable(true);
            dockBar.setVisibility(GONE);

            prevButton = new StepButton(context, false, str("morphe_one_card_prev"));
            prevButton.setOnClickListener(v -> OneCardFeedPatch.step(false));
            dockBar.addView(prevButton, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.START | Gravity.CENTER_VERTICAL));

            LinearLayout center = new LinearLayout(context);
            center.setOrientation(LinearLayout.VERTICAL);
            center.setGravity(Gravity.CENTER);

            dotsView = new ProgressDotsView(context);
            center.addView(dotsView, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            counterView = new TextView(context);
            counterView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            counterView.setIncludeFontPadding(false);
            counterView.setFontFeatureSettings("tnum");
            LinearLayout.LayoutParams counterParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            counterParams.topMargin = Dim.dp(3);
            center.addView(counterView, counterParams);

            dockBar.addView(center, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));

            nextButton = new StepButton(context, true, str("morphe_one_card_next"));
            nextButton.setOnClickListener(v -> OneCardFeedPatch.step(true));
            dockBar.addView(nextButton, new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.END | Gravity.CENTER_VERTICAL));

            addView(dockBar, new LayoutParams(
                    LayoutParams.MATCH_PARENT, Dim.dp(OneCardFeedPatch.DOCK_HEIGHT_DP), Gravity.BOTTOM));

            setOnApplyWindowInsetsListener((v, insets) -> {
                try {
                    updateLayout(false);
                } catch (Exception ex) {
                    Logger.printException(() -> "OneCardFeedDock insets failure", ex);
                }
                return insets;
            });
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            try {
                updateLayout(false);
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedDock onAttachedToWindow failure", ex);
            }
        }

        @Override
        protected void onConfigurationChanged(Configuration newConfig) {
            super.onConfigurationChanged(newConfig);
            try {
                feedLeftInWindowPx = -1;
                feedWidthPx = 0;
                updateLayout(true);
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedDock onConfigurationChanged failure", ex);
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            try {
                final boolean changed = oldw > 0 && oldh > 0 && (w != oldw || h != oldh);
                if (changed) {
                    feedLeftInWindowPx = -1;
                    feedWidthPx = 0;
                }
                updateLayout(changed);
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedDock onSizeChanged failure", ex);
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            try {
                final int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    dockBar.getHitRect(dockRect);
                    touchingDock = dockBar.getVisibility() == VISIBLE
                            && dockRect.contains((int) event.getX(), (int) event.getY());
                }
                if (!touchingDock) {
                    return false;
                }
                final boolean handled = super.dispatchTouchEvent(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    touchingDock = false;
                }
                return handled;
            } catch (Exception ex) {
                Logger.printException(() -> "OneCardFeedDock dispatchTouchEvent failure", ex);
                return false;
            }
        }

        void applyTheme(Context context) {
            final int bg = getThemeColor(context, android.R.attr.colorBackground, Color.BLACK);
            final double luminance = (0.2126 * Color.red(bg) + 0.7152 * Color.green(bg)
                    + 0.0722 * Color.blue(bg)) / 255.0;
            isDark = luminance <= 0.5;
            final int foreground = isDark ? Color.WHITE : 0xFF14161A;

            // Pure AMOLED black in dark themes, matching the Minimal preset.
            final int surfaceColor = isDark ? Color.BLACK : bg;
            dockBar.setBackgroundColor(surfaceColor);
            bottomScrim.setBackgroundColor(surfaceColor);
            prevButton.applyForeground(foreground);
            nextButton.applyForeground(foreground);
            dotsView.setInactiveColor(withAlpha(foreground, INACTIVE_DOT_ALPHA));
            counterView.setTextColor(withAlpha(foreground, COUNTER_ALPHA));
        }

        void syncBottomScrimVisibility() {
            final ViewGroup.LayoutParams scrimParams = bottomScrim.getLayoutParams();
            final boolean showScrim = dockBar.getVisibility() == VISIBLE
                    && OneCardFeedPatch.isNavBarHidden()
                    && !GlassNavigationBarPatch.isSideRailLayout()
                    && scrimParams != null && scrimParams.height > 0;
            final int target = showScrim ? VISIBLE : GONE;
            if (bottomScrim.getVisibility() != target) {
                bottomScrim.setVisibility(target);
            }
        }

        void renderState(int index, int total, @ColorInt int accent) {
            final boolean canPrev = index > 0;
            final boolean canNext = total <= 0 || index < total - 1;

            prevButton.setStepEnabled(canPrev);
            prevButton.setAccentColor(accent);
            nextButton.setStepEnabled(canNext && total != 0);
            nextButton.setAccentColor(accent);

            dotsView.setState(index, total, accent);
            if (total > 0) {
                final int shown = Math.max(1, Math.min(index + 1, total));
                counterView.setText(shown + " / " + total);
                counterView.setVisibility(VISIBLE);
            } else {
                counterView.setVisibility(GONE);
            }
        }

        void updateLayout(boolean sizeChanged) {
            updateLayout(sizeChanged, false);
        }

        @SuppressWarnings("deprecation")
        void updateLayout(boolean sizeChanged, boolean animateBottom) {
            final float density = getResources().getDisplayMetrics().density;
            if (density <= 0f) {
                return;
            }

            int sysLeft = 0;
            int sysTop = 0;
            int sysRight = 0;
            int sysBottom = 0;
            WindowInsets insets = getRootWindowInsets();
            if (insets != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                    sysLeft = bars.left;
                    sysTop = bars.top;
                    sysRight = bars.right;
                    sysBottom = bars.bottom;
                } else {
                    sysLeft = insets.getSystemWindowInsetLeft();
                    sysTop = insets.getSystemWindowInsetTop();
                    sysRight = insets.getSystemWindowInsetRight();
                    sysBottom = insets.getSystemWindowInsetBottom();
                }
            }

            View root = getRootView();
            final int rootWidth = root != null && root.getWidth() > 0 ? root.getWidth() : getWidth();
            final int rootHeight = root != null && root.getHeight() > 0 ? root.getHeight() : getHeight();
            getLocationInWindow(windowLocation);
            final int overlayLeft = windowLocation[0];
            final int overlayTop = windowLocation[1];
            final int overlayWidth = getWidth() > 0 ? getWidth() : rootWidth;
            final int overlayHeight = getHeight() > 0 ? getHeight() : rootHeight;
            final int overlayBottom = overlayTop + overlayHeight;

            final int belowOverlay = Math.max(0, rootHeight - overlayBottom);
            final int effectiveBottomInset = Math.max(0, sysBottom - belowOverlay);
            final int navClearancePx = Math.round(OneCardFeedPatch.getEffectiveNavClearanceDp() * density);
            final int dockHeightPx = Math.round(OneCardFeedPatch.getDockHeightDp(rootHeight / density) * density);
            final int bottomMargin = effectiveBottomInset + navClearancePx;

            int leftMargin = sysLeft;
            int rightMargin = sysRight;
            if (feedWidthPx > 0 && feedLeftInWindowPx >= 0 && overlayWidth > 0) {
                final int relLeft = Math.max(sysLeft, feedLeftInWindowPx - overlayLeft);
                final int relRight = Math.max(sysRight, overlayWidth - (feedLeftInWindowPx - overlayLeft + feedWidthPx));
                if (relLeft + relRight < overlayWidth * 0.6f) {
                    leftMargin = relLeft;
                    rightMargin = relRight;
                }
            }

            LayoutParams params = (LayoutParams) dockBar.getLayoutParams();
            final int oldBottomMargin = params.bottomMargin;
            if (params.height != dockHeightPx
                    || oldBottomMargin != bottomMargin
                    || params.leftMargin != leftMargin
                    || params.rightMargin != rightMargin) {
                params.height = dockHeightPx;
                params.bottomMargin = bottomMargin;
                params.leftMargin = leftMargin;
                params.rightMargin = rightMargin;
                dockBar.setLayoutParams(params);
                if (isInLayout()) {
                    post(dockBar::requestLayout);
                }

                dockBar.animate().cancel();
                if (animateBottom && !sizeChanged && dockBar.getVisibility() == VISIBLE
                        && oldBottomMargin != bottomMargin) {
                    // Glide from the previous visual Y to the new target with zero per-frame layout.
                    final float startOffset = dockBar.getTranslationY() + (bottomMargin - oldBottomMargin);
                    dockBar.setTranslationY(startOffset);
                    dockBar.animate()
                            .translationY(0f)
                            .setDuration(200L)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                } else {
                    dockBar.setTranslationY(0f);
                }
            }

            final int scrimHeight = Math.max(0, bottomMargin);
            final LayoutParams scrimParams = (LayoutParams) bottomScrim.getLayoutParams();
            if (scrimParams.height != scrimHeight
                    || scrimParams.leftMargin != leftMargin
                    || scrimParams.rightMargin != rightMargin) {
                scrimParams.height = scrimHeight;
                scrimParams.leftMargin = leftMargin;
                scrimParams.rightMargin = rightMargin;
                bottomScrim.setLayoutParams(scrimParams);
                if (isInLayout()) {
                    post(bottomScrim::requestLayout);
                }
            }
            syncBottomScrimVisibility();

            if (rootWidth > 0 && rootHeight > 0) {
                final int dockTopInWindow = overlayBottom - bottomMargin - dockHeightPx;
                OneCardFeedPatch.onWindowMetricsChanged(
                        rootWidth, rootHeight, sysTop, sysBottom, dockTopInWindow, sizeChanged);
            }
        }
    }

    /**
     * Bare (no-pill) navigation button with a crisp vector chevron and a short label.
     */
    private static final class StepButton extends LinearLayout {
        private final ChevronView chevron;
        private final TextView label;

        StepButton(Context context, boolean forward, String text) {
            super(context);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(Dim.dp12, 0, Dim.dp12, 0);
            setMinimumWidth(Dim.dp(68));
            setClickable(true);
            setFocusable(true);
            setContentDescription(text);

            chevron = new ChevronView(context, forward);
            label = new TextView(context);
            label.setText(text);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            label.setIncludeFontPadding(false);

            final int iconSize = Dim.dp(14);
            LayoutParams iconParams = new LayoutParams(iconSize, iconSize);
            LayoutParams textParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            if (forward) {
                iconParams.leftMargin = Dim.dp(5);
                addView(label, textParams);
                addView(chevron, iconParams);
            } else {
                iconParams.rightMargin = Dim.dp(5);
                addView(chevron, iconParams);
                addView(label, textParams);
            }
        }

        void applyForeground(@ColorInt int foreground) {
            label.setTextColor(withAlpha(foreground, 0.88f));
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(Dim.dp(18));
            mask.setColor(Color.WHITE);
            setBackground(new RippleDrawable(
                    ColorStateList.valueOf(withAlpha(foreground, RIPPLE_ALPHA)), null, mask));
        }

        void setAccentColor(@ColorInt int accent) {
            chevron.setColor(accent);
        }

        void setStepEnabled(boolean enabled) {
            setEnabled(enabled);
            setAlpha(enabled ? 1f : DISABLED_ALPHA);
        }
    }

    private static final class ChevronView extends View {
        private final boolean forward;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        ChevronView(Context context, boolean forward) {
            super(context);
            this.forward = forward;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(1.8f * getResources().getDisplayMetrics().density);
            paint.setColor(DEFAULT_DARK_ACCENT);
        }

        void setColor(@ColorInt int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                invalidate();
            }
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final float w = getWidth();
            final float h = getHeight();
            path.reset();
            if (forward) {
                path.moveTo(w * 0.36f, h * 0.22f);
                path.lineTo(w * 0.66f, h * 0.50f);
                path.lineTo(w * 0.36f, h * 0.78f);
            } else {
                path.moveTo(w * 0.64f, h * 0.22f);
                path.lineTo(w * 0.34f, h * 0.50f);
                path.lineTo(w * 0.64f, h * 0.78f);
            }
            canvas.drawPath(path, paint);
        }
    }

    /**
     * Sliding-window progress dots with an elongated active pill tinted to the current post.
     */
    private static final class ProgressDotsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final float dotPx;
        private final float edgeDotPx;
        private final float activeWidthPx;
        private final float gapPx;

        private int index;
        private int total;
        @ColorInt
        private int activeColor = DEFAULT_DARK_ACCENT;
        @ColorInt
        private int inactiveColor = withAlpha(Color.WHITE, INACTIVE_DOT_ALPHA);

        ProgressDotsView(Context context) {
            super(context);
            final float density = getResources().getDisplayMetrics().density;
            dotPx = 5f * density;
            edgeDotPx = 3.5f * density;
            activeWidthPx = 16f * density;
            gapPx = 6f * density;
        }

        void setInactiveColor(@ColorInt int color) {
            if (inactiveColor != color) {
                inactiveColor = color;
                invalidate();
            }
        }

        void setState(int index, int total, @ColorInt int activeColor) {
            final int oldCount = Math.min(Math.max(0, this.total), MAX_VISIBLE_DOTS);
            final int newCount = Math.min(Math.max(0, total), MAX_VISIBLE_DOTS);
            this.index = index;
            this.total = total;
            this.activeColor = activeColor;
            if (oldCount != newCount) {
                requestLayout();
            }
            invalidate();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            final int count = Math.min(Math.max(0, total), MAX_VISIBLE_DOTS);
            if (count <= 1) {
                setMeasuredDimension(0, 0);
                return;
            }
            final float width = activeWidthPx + (count - 1) * dotPx + (count - 1) * gapPx;
            setMeasuredDimension(Math.round(width + 2f), Math.round(dotPx + 2f));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final int packed = computeDotWindow(index, total, MAX_VISIBLE_DOTS);
            final int start = packed >>> 16;
            final int count = packed & 0xFFFF;
            if (count <= 1) {
                return;
            }

            final int clamped = Math.max(0, Math.min(index, total - 1));
            final float centerY = getHeight() * 0.5f;
            float x = 1f;
            for (int i = 0; i < count; i++) {
                final int itemIndex = start + i;
                if (itemIndex == clamped) {
                    paint.setColor(activeColor);
                    rect.set(x, centerY - dotPx * 0.5f, x + activeWidthPx, centerY + dotPx * 0.5f);
                    canvas.drawRoundRect(rect, dotPx * 0.5f, dotPx * 0.5f, paint);
                    x += activeWidthPx + gapPx;
                } else {
                    final boolean isMoreEdge = (i == 0 && start > 0)
                            || (i == count - 1 && start + count < total);
                    final float diameter = isMoreEdge ? edgeDotPx : dotPx;
                    paint.setColor(inactiveColor);
                    canvas.drawCircle(x + dotPx * 0.5f, centerY, diameter * 0.5f, paint);
                    x += dotPx + gapPx;
                }
            }
        }
    }
}
