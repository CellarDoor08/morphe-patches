/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.layout.mediaheight

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.opcode
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

internal const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/FeedMediaMaxHeightPatch;"

internal const val IMAGE_CROP_STRATEGY_CLASS =
    "Lcom/reddit/imagecomponent/composables/ImageCropStrategy;"

/**
 * Height of a gallery, from the size of its images and the media width.
 * Capped to 4:3 of the media width.
 */
internal object GalleryHeightFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "I",
    parameters = listOf("I", "Ljava/util/List;"),
    filters = listOf(
        literal(4f / 3f)
    )
)

/**
 * Height of a feed gallery for a given media width.
 * Without image sizes, capped to 4:3 of the media width.
 */
internal object FeedGalleryHeightForWidthFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "F",
    parameters = listOf("Z", "I", "L", "I", "L"),
    filters = listOf(
        methodCall(smali = "Ljava/lang/Math;->min(II)I")
    )
)

/**
 * Feed video composable. With a maximum aspect ratio set, caps the height to 4:3 of the media width.
 */
internal object FeedVideoFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("_media_video"),
        literal(4f / 3f)
    )
)

// region Reddit 2026.40.0 height-cap overrides and fit-without-cropping.

internal object IsFitWithoutCroppingSupportedFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "isFitWithoutCroppingSupported",
    returnType = "Z",
    parameters = listOf()
)

internal object GetFitContentScaleFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "getFitContentScale",
    returnType = "Ljava/lang/Object;",
    parameters = listOf()
)

internal object GetNoCropStrategyFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "getNoCropStrategy",
    returnType = "Ljava/lang/Object;",
    parameters = listOf()
)

/**
 * Shared wide-screen (600dp+) media cap that shrinks width and height so height stays at or
 * below min(64% of window height, 540dp). Verified on 2026.40.0.
 */
internal object LargeScreenMediaCapFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "L",
    parameters = listOf("F", "F", "Z", "L", "L", "I", "I"),
    filters = listOf(
        literal(0.64f),
        methodCall(smali = "Ljava/lang/Math;->min(FF)F", location = MatchAfterWithin(8))
    )
)

/**
 * toString of FeedMediaStyle, which carries the per-feed maxHeightToWidthRatio for images,
 * videos, and galleries (including the edge-to-edge home feed experiment). Verified on 2026.40.0.
 */
private object FeedMediaStyleToStringFingerprint : Fingerprint(
    name = "toString",
    returnType = "Ljava/lang/String;",
    parameters = listOf(),
    filters = listOf(
        string("FeedMediaStyle(insetEnabled=", StringComparisonType.STARTS_WITH),
        string(", maxHeightToWidthRatio=")
    )
)

/**
 * Constructor of FeedMediaStyle(maxHeightToWidthRatio, insetEnabled). Verified on 2026.40.0.
 */
internal object FeedMediaStyleConstructorFingerprint : Fingerprint(
    classFingerprint = FeedMediaStyleToStringFingerprint,
    name = "<init>",
    returnType = "V",
    parameters = listOf("Ljava/lang/Float;", "Z")
)

/**
 * Checks whether an image is taller than 4:3 (height to width). Verified on 2026.40.0.
 */
internal object TallImageCheckFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "Z",
    parameters = listOf("I", "I"),
    filters = listOf(
        literal(4f / 3f),
        methodCall(smali = "Ljava/lang/Float;->valueOf(F)Ljava/lang/Float;", location = MatchAfterWithin(3))
    )
)

/**
 * ContentScale.Crop read inside the feed video composable, used for both the video surface
 * and its poster thumbnail. Also locates the ContentScale.Crop field. Verified on 2026.40.0.
 */
internal object FeedVideoContentScaleFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("_media_video"),
        fieldAccess(opcode = Opcode.SGET_OBJECT),
        string("video_ad_ended_secondary_action", location = MatchAfterWithin(4))
    )
) {
    const val CONTENT_SCALE_MATCH = 1
}

private val contentScaleCropField
    get() = FeedVideoContentScaleFingerprint
        .instructionMatches[FeedVideoContentScaleFingerprint.CONTENT_SCALE_MATCH]
        .fieldReference

/**
 * Static initializer of ContentScale.Companion. Compose initializes Fit immediately after Crop.
 * Verified on 2026.40.0.
 */
internal object ContentScaleCompanionFingerprint : Fingerprint(
    definingClass = { contentScaleCropField.definingClass },
    name = "<clinit>",
    filters = listOf(
        fieldAccess(
            reference = { contentScaleCropField },
            opcode = Opcode.SPUT_OBJECT
        ),
        fieldAccess(
            opcode = Opcode.SPUT_OBJECT,
            type = { contentScaleCropField.type },
            location = MatchAfterWithin(6)
        )
    )
) {
    const val FIT_FIELD_MATCH = 1
}

/**
 * `if (!applyInset)` guard in the feed video composable that restricts Modifier.aspectRatio
 * sizing to non-inset videos. Verified on 2026.40.0.
 */
internal object FeedVideoAspectRatioFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("_media_video"),
        methodCall(reference = { LargeScreenMediaCapFingerprint.originalMethod }),
        literal(1.0f),
        opcode(Opcode.IF_NEZ, location = MatchAfterWithin(8)),
        // Modifier.aspectRatio(ratio, matchHeightConstraintsFirst).
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf("F", "L", "Z"),
            returnType = "L",
            location = MatchAfterWithin(8)
        )
    )
) {
    const val ASPECT_RATIO_GUARD_MATCH = 3
}

/**
 * Feed image composable (both modern PostImageComponent and legacy paths). Verified on 2026.40.0.
 */
internal object FeedImageComposableFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("_self_image"),
        methodCall(reference = { TallImageCheckFingerprint.originalMethod })
    )
)

/**
 * Container of the legacy feed image composable, which clamps height to the screen height in dp.
 * Verified on 2026.40.0.
 */
internal object LegacyFeedImageContainerFingerprint : Fingerprint(
    definingClass = { FeedImageComposableFingerprint.originalClassDef.type },
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "V",
    parameters = listOf("L", "F", "L", "L", "I"),
    filters = listOf(
        methodCall(smali = "Ljava/lang/Float;->isNaN(F)Z"),
        literal(400.0f, location = MatchAfterWithin(5))
    )
)

/**
 * Post image component composables that choose ImageCropStrategy.TOP_CROP / CENTER_CROP for
 * bitmap-level decoding. Use with matchAll(). Verified on 2026.40.0.
 */
internal object PostImageCropStrategyFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "V",
    filters = listOf(
        fieldAccess(
            definingClass = IMAGE_CROP_STRATEGY_CLASS,
            name = "TOP_CROP",
            opcode = Opcode.SGET_OBJECT
        )
    )
)

/**
 * Feed gallery composable. Defaults its item ContentScale to ContentScale.Crop.
 * Verified on 2026.40.0.
 */
internal object FeedGalleryContentScaleFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        fieldAccess(
            reference = { contentScaleCropField },
            opcode = Opcode.SGET_OBJECT
        ),
        string("_image_gallery")
    )
) {
    const val CONTENT_SCALE_MATCH = 0
}

/**
 * Legacy feed image composable lambda. Picks ContentScale.Crop or ContentScale.FillWidth.
 * Verified on 2026.40.0.
 */
internal object LegacyFeedImageContentScaleFingerprint : Fingerprint(
    name = "invoke",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;"),
    filters = listOf(
        string("post_image"),
        fieldAccess(
            reference = { contentScaleCropField },
            opcode = Opcode.SGET_OBJECT,
            location = MatchAfterWithin(8)
        ),
        fieldAccess(
            opcode = Opcode.SGET_OBJECT,
            type = { contentScaleCropField.type },
            location = MatchAfterWithin(6)
        ),
        string("post_image_loading")
    )
) {
    const val CROP_SCALE_MATCH = 1
    const val FILL_WIDTH_SCALE_MATCH = 2
}

/**
 * onDraw of Reddit's two Compose async image painters (Glide-backed and coroutine-backed).
 * Used to locate each class's getIntrinsicSize() method. Use with matchAll().
 * Verified on 2026.40.0.
 */
internal object AsyncPainterOnDrawFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("L"),
    filters = listOf(
        string(
            "This image loader and its Composable are both unconstrained in width and height.",
            StringComparisonType.STARTS_WITH
        )
    )
)

// endregion
