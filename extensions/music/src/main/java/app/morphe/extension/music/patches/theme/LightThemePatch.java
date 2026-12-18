/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/6665
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.theme;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableContainer;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.ImageView;
import android.widget.PopupWindow;
import android.widget.Switch;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.music.patches.ChangeHeaderPatch;
import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.ResourceType;
import app.morphe.extension.shared.ResourceUtils;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.utils.ActivityLifecycleAdapter;

/**
 * The app has no light theme, so every window is inverted with its colors kept,
 * and photos are inverted a second time to show their own colors.
 */
@SuppressWarnings("unused")
public class LightThemePatch {

    /**
     * The setting takes effect after a restart, so it is read once.
     */
    private static final boolean ENABLED = Settings.LIGHT_THEME.get();

    /**
     * Inverts the brightness and keeps how far each channel is from gray, so hue and saturation
     * stay the same. Applied twice it gives the original color, so one filter serves the window
     * and the photos in it. A hue rotation would clip bright saturated photo colors instead.
     */
    private static final float[] INVERT_MATRIX = {
            1 / 3f, -2 / 3f, -2 / 3f, 0, 255,
            -2 / 3f, 1 / 3f, -2 / 3f, 0, 255,
            -2 / 3f, -2 / 3f, 1 / 3f, 0, 255,
            0, 0, 0, 1, 0
    };

    private static final ColorMatrixColorFilter INVERT_FILTER = new ColorMatrixColorFilter(INVERT_MATRIX);

    /**
     * A photo under text, lightened so the text over it, which is inverted to dark, stays
     * readable. The layer inverts it once more, which this filter undoes first.
     */
    private static final ColorMatrixColorFilter BACKDROP_FILTER = createBackdropFilter();

    /**
     * Lower than this, a full width image at the top is not the header of a page.
     */
    private static final int MIN_HEADER_HEIGHT_DP = 40;

    /**
     * The artwork of the player, which fills the top with the window when tapped.
     */
    private static final int PLAYER_THUMBNAIL_ID = ResourceUtils.getIdentifier(ResourceType.ID, "player_thumbnail");

    /**
     * The bitmaps of the photos Glide loaded. Glide hands the same bitmap to every drawable
     * it makes for one load, and the app wraps it into drawables too.
     */
    private static final Set<Bitmap> photoBitmaps =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final Set<Drawable> photoDrawables =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * The filter this class set on each drawable of a photo or switch thumb.
     */
    private static final Map<Drawable, ColorFilter> filteredDrawables = new WeakHashMap<>();

    private static boolean isWatchingActivities;

    /**
     * The header logos of the app. The ones of the Change header patch come from its settings.
     */
    private static final String[] APP_HEADER_LOGO_NAMES = {
            "action_bar_logo_ringo2",
            "action_bar_logo_ringo3"
    };

    /**
     * Each header logo, and its light version.
     */
    @Nullable
    private static Map<Bitmap, Bitmap> headerLogos;

    private static final Drawable NOT_HEADER_LOGO = new ColorDrawable();

    /**
     * Each drawable an image view showed, and its light header logo or {@link #NOT_HEADER_LOGO}.
     */
    private static final Map<Drawable, Drawable> lightHeaderLogos = new WeakHashMap<>();

    private static final Set<View> invertedWindows =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static ColorMatrixColorFilter createBackdropFilter() {
        final float scale = 0.45f;
        final float offset = 255 * (1 - scale);
        ColorMatrix matrix = new ColorMatrix(new float[]{
                scale, 0, 0, 0, offset,
                0, scale, 0, 0, offset,
                0, 0, scale, 0, offset,
                0, 0, 0, 1, 0
        });
        matrix.postConcat(new ColorMatrix(INVERT_MATRIX));
        return new ColorMatrixColorFilter(matrix);
    }

    /**
     * Injection point.
     */
    public static void applyLightTheme(Activity activity) {
        if (!ENABLED || isWatchingActivities) return;
        isWatchingActivities = true;

        // Settings and other screens are activities of their own. Each is inverted when it resumes,
        // this one included, as its window features are set by then, and it has not drawn yet.
        activity.getApplication().registerActivityLifecycleCallbacks(new ActivityLifecycleAdapter() {
            @Override
            public void onActivityResumed(@NonNull Activity resumed) {
                applyToWindow(resumed);
            }
        });
    }

    private static void applyToWindow(Activity activity) {
        try {
            if (activity.isFinishing()) return;

            Window window = activity.getWindow();
            invertWindow(window.getDecorView());
            setLightSystemBars(window);
        } catch (Exception ex) {
            Logger.printException(() -> "applyLightTheme failure", ex);
        }
    }

    /**
     * Injection point.
     * <p>
     * Dialogs and sheets are windows of their own, which the activity layer does not reach.
     * The window is added but not drawn yet, so it never shows dark.
     */
    public static void onDialogShown(Dialog dialog) {
        try {
            if (!ENABLED) return;

            Window window = dialog.getWindow();
            if (window != null) {
                invertWindow(window.getDecorView());
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onDialogShown failure", ex);
        }
    }

    /**
     * Injection point.
     */
    public static void onPopupShown(PopupWindow popup) {
        try {
            if (!ENABLED) return;

            View contentView = popup.getContentView();
            if (contentView != null) {
                invertWindow(contentView.getRootView());
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onPopupShown failure", ex);
        }
    }

    private static void invertWindow(View rootView) {
        if (!invertedWindows.add(rootView)) return;

        Paint paint = new Paint();
        paint.setColorFilter(INVERT_FILTER);
        rootView.setLayerType(View.LAYER_TYPE_HARDWARE, paint);

        final float density = rootView.getResources().getDisplayMetrics().density;

        // Images are often set after the layout pass without a new one, so every frame is checked.
        rootView.getViewTreeObserver().addOnPreDrawListener(() -> {
            try {
                restorePhotos(rootView, density);
            } catch (Exception ex) {
                Logger.printException(() -> "restorePhotos failure", ex);
            }
            return true;
        });
    }

    private static void setLightSystemBars(Window window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                // The system draws the bar icons outside the inverted layer.
                final int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBars, lightBars);
            }
        }
    }

    /**
     * Injection point.
     * <p>
     * Called by Glide with the model of a request, usually its url, and the loaded image.
     */
    public static void onImageLoaded(Object model, Object image) {
        try {
            if (!ENABLED) return;

            final boolean isPhoto = isPhotoModel(model);

            // Glide reuses the bitmaps of released images for new ones, so a bitmap that held
            // a photo can hold an icon later.
            if (image instanceof Bitmap bitmap) {
                setPhoto(photoBitmaps, bitmap, isPhoto);
            } else if (image instanceof BitmapDrawable bitmapDrawable) {
                setPhoto(photoBitmaps, bitmapDrawable.getBitmap(), isPhoto);
            } else if (image instanceof Drawable drawable) {
                setPhoto(photoDrawables, drawable, isPhoto);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "onImageLoaded failure", ex);
        }
    }

    private static <T> void setPhoto(Set<T> photos, T image, boolean isPhoto) {
        if (isPhoto) {
            photos.add(image);
        } else {
            photos.remove(image);
        }
    }

    /**
     * Injection point.
     * <p>
     * Called when the app wraps a loaded bitmap into its own drawable.
     */
    public static void onImageDrawable(Drawable drawable, Bitmap bitmap) {
        if (bitmap != null && photoBitmaps.contains(bitmap)) {
            photoDrawables.add(drawable);
        }
    }

    /**
     * Everything the app loads from the network is a photo: album art, thumbnails, avatars and
     * the covers of auto playlists. A resource id is an icon of the app, and a drawable or bitmap
     * passed in directly is a placeholder.
     */
    private static boolean isPhotoModel(Object model) {
        return model != null
                && !(model instanceof Integer)
                && !(model instanceof Drawable)
                && !(model instanceof Bitmap);
    }

    private static void restorePhotos(View view, float density) {
        if (view.getVisibility() != View.VISIBLE) return;

        if (view instanceof ImageView imageView) {
            Drawable drawable = imageView.getDrawable();
            Drawable lightLogo = getLightHeaderLogo(imageView, drawable);
            if (lightLogo != null) {
                imageView.setImageDrawable(lightLogo);
                return;
            }

            ColorFilter filter = null;
            if (isPhoto(drawable)) {
                filter = isBackdrop(imageView, density) ? BACKDROP_FILTER : INVERT_FILTER;
            }

            // Not ImageView.setColorFilter(), which passes the filter on to the next drawables of the
            // view, nor a filter of the view, which would also cover the fade of HeaderFadeLayout.
            setDrawableFilter(drawable, filter);
        } else if (view instanceof Switch switchView) {
            // The white thumb of a switch that is off would turn black.
            setDrawableFilter(switchView.getThumbDrawable(), INVERT_FILTER);
        } else if (view instanceof ViewGroup group) {
            for (int i = 0, count = group.getChildCount(); i < count; i++) {
                restorePhotos(group.getChildAt(i), density);
            }
        }
    }

    /**
     * @return The header logo with its icon in its own colors and its white name inverted to black,
     *         or null if the drawable is not a header logo.
     */
    @Nullable
    private static Drawable getLightHeaderLogo(ImageView imageView, @Nullable Drawable drawable) {
        if (drawable == null) return null;

        Drawable lightLogo = lightHeaderLogos.get(drawable);
        if (lightLogo == null) {
            lightLogo = NOT_HEADER_LOGO;
            Bitmap lightBitmap = findLightHeaderLogo(drawable);
            if (lightBitmap != null) {
                lightLogo = new BitmapDrawable(imageView.getResources(), lightBitmap);
                // A logo without colors looks the same in light, and would be found as a logo again.
                lightHeaderLogos.put(lightLogo, NOT_HEADER_LOGO);
            }
            lightHeaderLogos.put(drawable, lightLogo);
        }
        return lightLogo == NOT_HEADER_LOGO ? null : lightLogo;
    }

    /**
     * The app and this class can load one resource into separate drawable states,
     * so a header logo is recognized by its pixels.
     */
    @Nullable
    private static Bitmap findLightHeaderLogo(Drawable drawable) {
        final int width = drawable.getIntrinsicWidth();
        final int height = drawable.getIntrinsicHeight();
        Bitmap bitmap = null;
        try {
            for (Map.Entry<Bitmap, Bitmap> logo : getHeaderLogos().entrySet()) {
                Bitmap original = logo.getKey();
                if (original.getWidth() != width || original.getHeight() != height) continue;

                if (bitmap == null) {
                    bitmap = drawToBitmap(drawable);
                }
                if (bitmap.sameAs(original)) return logo.getValue();
            }
            return null;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static Map<Bitmap, Bitmap> getHeaderLogos() {
        if (headerLogos == null) {
            Map<Bitmap, Bitmap> logos = new HashMap<>();
            for (String name : APP_HEADER_LOGO_NAMES) {
                final int id = ResourceUtils.getIdentifier(ResourceType.DRAWABLE, name);
                if (id != 0) {
                    addHeaderLogo(logos, Utils.getContext().getDrawable(id));
                }
            }
            for (ChangeHeaderPatch.HeaderLogo logo : ChangeHeaderPatch.HeaderLogo.values()) {
                addHeaderLogo(logos, logo.getPreview());
            }
            headerLogos = logos;
        }
        return headerLogos;
    }

    private static void addHeaderLogo(Map<Bitmap, Bitmap> logos, @Nullable Drawable logo) {
        if (logo != null && logo.getIntrinsicWidth() > 0 && logo.getIntrinsicHeight() > 0) {
            Bitmap original = drawToBitmap(logo);
            logos.put(original, createLightHeaderLogo(original));
        }
    }

    private static Bitmap drawToBitmap(Drawable drawable) {
        Bitmap bitmap = Bitmap.createBitmap(
                drawable.getIntrinsicWidth(), drawable.getIntrinsicHeight(), Bitmap.Config.ARGB_8888);
        Rect bounds = drawable.copyBounds();
        drawable.setBounds(0, 0, bitmap.getWidth(), bitmap.getHeight());
        drawable.draw(new Canvas(bitmap));
        drawable.setBounds(bounds);
        return bitmap;
    }

    /**
     * The icon keeps its own colors, so its pixels are inverted here and the window inverts them
     * back, while the white or gray name is inverted to black with the window. Custom logos differ
     * in layout, so the icon is found by color: a colored pixel, or a white or gray one between
     * colored pixels of its row, like the play symbol inside the circle.
     */
    private static Bitmap createLightHeaderLogo(Bitmap original) {
        final int width = original.getWidth();
        final int height = original.getHeight();

        Bitmap light = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Paint paint = new Paint();
        paint.setColorFilter(INVERT_FILTER);
        new Canvas(light).drawBitmap(original, 0, 0, paint);

        int[] pixels = new int[width * height];
        int[] invertedPixels = new int[width * height];
        original.getPixels(pixels, 0, width, 0, 0, width, height);
        light.getPixels(invertedPixels, 0, width, 0, 0, width, height);

        for (int row = 0; row < pixels.length; row += width) {
            int first = -1;
            int last = -1;
            for (int x = 0; x < width; x++) {
                if (isColored(pixels[row + x])) {
                    if (first < 0) first = x;
                    last = x;
                }
            }
            if (first >= 0) {
                System.arraycopy(invertedPixels, row + first, pixels, row + first, last - first + 1);
            }
        }

        light.setPixels(pixels, 0, width, 0, 0, width, height);
        return light;
    }

    /**
     * Faint pixels and gray ones, which the edges of white text blend into, are not colored.
     */
    private static boolean isColored(int pixel) {
        final int red = Color.red(pixel);
        final int green = Color.green(pixel);
        final int blue = Color.blue(pixel);
        return Color.alpha(pixel) >= 64
                && Math.max(red, Math.max(green, blue)) - Math.min(red, Math.min(green, blue)) >= 48;
    }

    private static void setDrawableFilter(@Nullable Drawable drawable, @Nullable ColorFilter filter) {
        if (drawable != null && filteredDrawables.get(drawable) != filter) {
            drawable.mutate().setColorFilter(filter);
            filteredDrawables.put(drawable, filter);
        }
    }

    private static boolean isPhoto(Drawable drawable) {
        if (drawable instanceof DrawableContainer) {
            drawable = drawable.getCurrent();
        }
        if (drawable == null) return false;

        if (drawable instanceof LayerDrawable layers) {
            // Glide fades a loaded image in over its placeholder.
            for (int i = 0, count = layers.getNumberOfLayers(); i < count; i++) {
                if (isPhoto(layers.getDrawable(i))) return true;
            }
            return false;
        }

        return photoDrawables.contains(drawable)
                || (drawable instanceof BitmapDrawable bitmapDrawable
                && photoBitmaps.contains(bitmapDrawable.getBitmap()));
    }

    /**
     * A photo the app draws white text over, darkened for it, such as the header of a page or
     * the blurred strip under the title of a speed dial tile. The text is inverted to dark,
     * so the photo is lightened instead. The header spans the whole window from its top edge,
     * as long as it has not scrolled away, while the player in landscape is lower.
     */
    private static boolean isBackdrop(ImageView imageView, float density) {
        final int width = imageView.getWidth();
        final int height = imageView.getHeight();
        if (width == 0 || height == 0 || imageView.getId() == PLAYER_THUMBNAIL_ID) return false;

        if (width >= height * 3) {
            return true;
        }

        int[] location = new int[2];
        imageView.getLocationInWindow(location);
        return location[1] <= 0
                && width >= imageView.getRootView().getWidth()
                && height >= MIN_HEADER_HEIGHT_DP * density;
    }
}
