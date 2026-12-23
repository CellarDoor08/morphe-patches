/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3516
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.layout.mediaheight

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patches.reddit.layout.fullwidth.FeedImageMaxHeightFingerprint
import app.morphe.patches.reddit.layout.fullwidth.FeedImageSizeFingerprint
import app.morphe.patches.reddit.layout.fullwidth.FeedVideoHeightFingerprint
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.patches.reddit.misc.version.is_2026_24_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_40_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_41_0_or_greater
import app.morphe.patches.reddit.misc.version.versionCheckPatch
import app.morphe.patches.reddit.shared.Constants.COMPATIBILITY_REDDIT
import app.morphe.util.findInstructionIndicesReversed
import app.morphe.util.findInstructionIndicesReversedOrThrow
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.util.logging.Logger

/**
 * Opcode sequence that scales an image's height to the target width and compares it against the
 * screen height: `int scaled = (int) (imgH * ((float) width / imgW)); if (scaled <= screenH)`.
 */
private val IMAGE_SCREEN_HEIGHT_CAP_OPCODES = listOf(
    Opcode.INT_TO_FLOAT,
    Opcode.INT_TO_FLOAT,
    Opcode.DIV_FLOAT_2ADDR,
    Opcode.INT_TO_FLOAT,
    Opcode.MUL_FLOAT_2ADDR,
    Opcode.FLOAT_TO_INT,
    Opcode.IF_LE
)

/**
 * Replaces each `width * 4 / 3` with the configured maximum height for that width.
 */
private fun MutableMethod.replaceIntMaxHeight(): Int {
    val divideByThree = literal(3, listOf(Opcode.DIV_INT_LIT8, Opcode.DIV_INT_LIT16))
    val indices = findInstructionIndicesReversed(
        literal(4, listOf(Opcode.MUL_INT_LIT8, Opcode.MUL_INT_LIT16))
    ).filter { index ->
        val multiply = getInstruction<TwoRegisterInstruction>(index)
        val divide = instructions.getOrNull(index + 1) ?: return@filter false
        divideByThree.matches(this, divide) &&
                (divide as TwoRegisterInstruction).registerB == multiply.registerA
    }

    indices.forEach { index ->
        val widthRegister = getInstruction<TwoRegisterInstruction>(index).registerB
        val resultRegister = getInstruction<TwoRegisterInstruction>(index + 1).registerA
        replaceInstruction(
            index,
            "invoke-static { v$widthRegister }, $EXTENSION_CLASS->getMaxHeight(I)I"
        )
        replaceInstruction(index + 1, "move-result v$resultRegister")
    }
    return indices.size
}

/**
 * Replaces each 4:3 float constant with the configured maximum height to width ratio.
 */
private fun MutableMethod.replaceFloatMaxHeightRatio(): Int {
    val indices = findInstructionIndicesReversed(literal(4f / 3f, listOf(Opcode.CONST)))

    indices.forEach { index ->
        val register = getInstruction<OneRegisterInstruction>(index).registerA
        replaceInstruction(index, "invoke-static { }, $EXTENSION_CLASS->getMaxHeightRatio()F")
        addInstruction(index + 1, "move-result v$register")
    }
    return indices.size
}

@Suppress("unused")
val feedMediaMaxHeightPatch = patch(
    name = "Feed media max height",
    description = "Adds an option to change the maximum height of images, videos and galleries in the feed."
) {
    compatibleWith(COMPATIBILITY_REDDIT)

    dependsOn(settingsPatch, versionCheckPatch)

    execute {
        if (!is_2026_24_0_or_greater) {
            return@execute Logger.getLogger(this::class.java.name).warning(
                "'Feed media max height' requires Reddit 2026.24.0+"
            )
        }

        // Media is cropped to at most 4:3 (height to width) of the media width.
        listOf(
            FeedImageMaxHeightFingerprint,
            FeedVideoHeightFingerprint,
            FeedGalleryHeightForWidthFingerprint
        ).forEach { fingerprint ->
            if (fingerprint.method.replaceIntMaxHeight() == 0) {
                throw PatchException("Could not find the max height of ${fingerprint.method.name}")
            }
        }

        listOf(
            FeedImageSizeFingerprint,
            GalleryHeightFingerprint,
            FeedVideoFingerprint
        ).forEach { fingerprint ->
            if (fingerprint.method.replaceFloatMaxHeightRatio() == 0) {
                throw PatchException("Could not find the max height ratio of ${fingerprint.method.name}")
            }
        }

        // Only verified against Reddit 2026.40.0 for now; leave other versions untouched.
        if (is_2026_40_0_or_greater && !is_2026_41_0_or_greater) {
            overrideExtraHeightCapsAndEnableFit()
        }

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

/**
 * Removes Reddit's extra height caps (wide-screen 64%/540dp cap, home-feed experiment ratio,
 * and single-screen image cap), switches feed images and videos to aspect-ratio sizing from
 * the actual card width, and wires the optional fit-without-cropping mode.
 */
private fun overrideExtraHeightCapsAndEnableFit() {
    // Resolve shared references before mutating any of the target methods.
    val cropField = FeedVideoContentScaleFingerprint
        .instructionMatches[FeedVideoContentScaleFingerprint.CONTENT_SCALE_MATCH]
        .fieldReference
    val fitField = ContentScaleCompanionFingerprint
        .instructionMatches[ContentScaleCompanionFingerprint.FIT_FIELD_MATCH]
        .fieldReference
    val contentScaleType = fitField.type

    wireExtensionHelpers(fitField)
    overrideLargeScreenHeightCap()
    overrideFeedMediaStyleRatio()
    patchFeedImages(cropField, contentScaleType)
    patchFeedGalleries(contentScaleType)
    patchFeedVideos(contentScaleType)
}

/**
 * Exposes ContentScale.Fit and ImageCropStrategy.NONE to the extension and marks the
 * fit-without-cropping setting as supported.
 */
private fun wireExtensionHelpers(fitField: FieldReference) {
    GetFitContentScaleFingerprint.method.addInstructions(
        0,
        """
            sget-object t0, $fitField
            return-object t0
        """
    )

    GetNoCropStrategyFingerprint.method.addInstructions(
        0,
        """
            sget-object t0, $IMAGE_CROP_STRATEGY_CLASS->NONE:$IMAGE_CROP_STRATEGY_CLASS
            return-object t0
        """
    )

    IsFitWithoutCroppingSupportedFingerprint.method.returnEarly(true)
}

/**
 * Lets a custom max height ratio bypass Reddit's wide-screen 64% / 540dp media cap.
 */
private fun overrideLargeScreenHeightCap() {
    LargeScreenMediaCapFingerprint.method.addInstructions(
        0,
        """
            invoke-static { p2 }, $EXTENSION_CLASS->shouldApplyLargeScreenCap(Z)Z
            move-result p2
        """
    )
}

/**
 * Overrides FeedMediaStyle.maxHeightToWidthRatio so Reddit's home-feed experiment cannot
 * cap media to 1.25/1.33, and so images and videos take the aspect-ratio sizing path.
 */
private fun overrideFeedMediaStyleRatio() {
    FeedMediaStyleConstructorFingerprint.method.addInstructions(
        0,
        """
            invoke-static { p1 }, $EXTENSION_CLASS->getFeedMediaStyleMaxRatio(Ljava/lang/Float;)Ljava/lang/Float;
            move-result-object p1
        """
    )
}

/**
 * Updates modern and legacy feed image paths: lifts the single-screen height cap, keeps tall
 * images on the aspect-ratio path, skips bitmap-level pre-cropping, and optionally uses Fit.
 */
private fun patchFeedImages(cropField: FieldReference, contentScaleType: String) {
    // Runs strictly after the 32dp inset conversion so FullWidthFeedMediaPatch's cached
    // instruction index on FeedImageSizeFingerprint stays valid.
    FeedImageSizeFingerprint.method.liftImageScreenHeightCap()

    // Resolve the container before mutating FeedImageComposableFingerprint in the same class.
    LegacyFeedImageContainerFingerprint.method.addInstructions(
        0,
        """
            invoke-static { p1 }, $EXTENSION_CLASS->getLegacyContainerMaxHeightDp(F)F
            move-result p1
        """
    )

    val tallImageCheck = TallImageCheckFingerprint.originalMethod
    FeedImageComposableFingerprint.method.apply {
        findInstructionIndicesReversedOrThrow(
            fieldAccess(reference = cropField, opcode = Opcode.SGET_OBJECT)
        ).forEach { index ->
            overrideContentScaleAt(index, contentScaleType)
        }

        findInstructionIndicesReversedOrThrow(
            methodCall(reference = tallImageCheck)
        ).forEach { callIndex ->
            val resultIndex = callIndex + 1
            val register = getInstruction<OneRegisterInstruction>(resultIndex).registerA
            addInstructions(
                resultIndex + 1,
                """
                    invoke-static { v$register }, $EXTENSION_CLASS->shouldUseTallImageFallback(Z)Z
                    move-result v$register
                """
            )
        }
    }

    val cropStrategyMatches = PostImageCropStrategyFingerprint.matchAll()
    if (cropStrategyMatches.isEmpty()) {
        throw PatchException("Could not find post image crop strategy methods")
    }
    cropStrategyMatches.forEach { match ->
        match.method.overrideBitmapCropStrategies()
    }

    LegacyFeedImageContentScaleFingerprint.let { fingerprint ->
        val matches = fingerprint.instructionMatches
        val cropIndex = matches[LegacyFeedImageContentScaleFingerprint.CROP_SCALE_MATCH].index
        val fillWidthIndex = matches[LegacyFeedImageContentScaleFingerprint.FILL_WIDTH_SCALE_MATCH].index

        // Patch in reverse instruction order so earlier indices stay valid.
        fingerprint.method.apply {
            overrideContentScaleAt(fillWidthIndex, contentScaleType)
            overrideContentScaleAt(cropIndex, contentScaleType)
            liftImageScreenHeightCap()
        }
    }

    preserveLoadedPainterAspectRatio()
}

/**
 * Allows feed videos to use aspect-ratio sizing even when inset, and optionally switches
 * both the video surface and its poster thumbnail to ContentScale.Fit.
 */
private fun patchFeedVideos(contentScaleType: String) {
    val contentScaleIndex = FeedVideoContentScaleFingerprint
        .instructionMatches[FeedVideoContentScaleFingerprint.CONTENT_SCALE_MATCH]
        .index
    val aspectRatioGuardIndex = FeedVideoAspectRatioFingerprint
        .instructionMatches[FeedVideoAspectRatioFingerprint.ASPECT_RATIO_GUARD_MATCH]
        .index

    // Patch in reverse instruction order so contentScaleIndex stays valid.
    // Uses if-eqz + goto (not if-nez) so FullWidthFeedMediaPatch's FeedVideoInsetFingerprint
    // still matches the original `if-nez` guard right after these 4 instructions.
    FeedVideoContentScaleFingerprint.method.apply {
        addInstructions(
            aspectRatioGuardIndex,
            """
                invoke-static { }, $EXTENSION_CLASS->shouldUseAspectRatioSizing()Z
                move-result t0
                if-eqz t0, :check_inset
                goto :use_aspect_ratio
            """,
            ExternalLabel("check_inset", getInstruction(aspectRatioGuardIndex)),
            ExternalLabel("use_aspect_ratio", getInstruction(aspectRatioGuardIndex + 1))
        )
        overrideContentScaleAt(contentScaleIndex, contentScaleType)
    }
}

/**
 * Optionally switches the default ContentScale of feed galleries from Crop to Fit.
 */
private fun patchFeedGalleries(contentScaleType: String) {
    val index = FeedGalleryContentScaleFingerprint
        .instructionMatches[FeedGalleryContentScaleFingerprint.CONTENT_SCALE_MATCH]
        .index
    FeedGalleryContentScaleFingerprint.method.overrideContentScaleAt(index, contentScaleType)
}

/**
 * Replaces a `sget-object` ContentScale result with ContentScale.Fit when enabled.
 */
private fun MutableMethod.overrideContentScaleAt(index: Int, contentScaleType: String) {
    val register = getInstruction<OneRegisterInstruction>(index).registerA
    addInstructions(
        index + 1,
        """
            invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS->getContentScale(Ljava/lang/Object;)Ljava/lang/Object;
            move-result-object v$register
            check-cast v$register, $contentScaleType
        """
    )
}

/**
 * Routes TOP_CROP and CENTER_CROP loads through [EXTENSION_CLASS] so Glide does not
 * pre-crop bitmaps to window dimensions before Compose applies aspect-ratio sizing or Fit.
 */
private fun MutableMethod.overrideBitmapCropStrategies() {
    listOf("TOP_CROP", "CENTER_CROP").forEach { strategyName ->
        findInstructionIndicesReversed(
            fieldAccess(
                definingClass = IMAGE_CROP_STRATEGY_CLASS,
                name = strategyName,
                opcode = Opcode.SGET_OBJECT
            )
        ).forEach { index ->
            val register = getInstruction<OneRegisterInstruction>(index).registerA
            addInstructions(
                index + 1,
                """
                    invoke-static/range { v$register .. v$register }, $EXTENSION_CLASS->getImageCropStrategy(Ljava/lang/Object;)Ljava/lang/Object;
                    move-result-object v$register
                    check-cast v$register, $IMAGE_CROP_STRATEGY_CLASS
                """
            )
        }
    }
}

/**
 * Raises the single-screen height cap applied to a scaled image height, up to the safe
 * decode limit in [EXTENSION_CLASS].
 */
private fun MutableMethod.liftImageScreenHeightCap() {
    val patternSize = IMAGE_SCREEN_HEIGHT_CAP_OPCODES.size
    val startIndex = (0..instructions.size - patternSize).singleOrNull { start ->
        IMAGE_SCREEN_HEIGHT_CAP_OPCODES.indices.all { offset ->
            instructions[start + offset].opcode == IMAGE_SCREEN_HEIGHT_CAP_OPCODES[offset]
        }
    } ?: throw PatchException("Could not uniquely find image screen height cap in $name")

    val ifLeIndex = startIndex + patternSize - 1
    val widthRegister = getInstruction<TwoRegisterInstruction>(startIndex).registerB
    val screenHeightRegister = getInstruction<TwoRegisterInstruction>(ifLeIndex).registerB
    addInstructions(
        ifLeIndex,
        """
            invoke-static { v$screenHeightRegister, v$widthRegister }, $EXTENSION_CLASS->getMaxImageHeightPx(II)I
            move-result v$screenHeightRegister
        """
    )
}

/**
 * Tail of Reddit's async Compose painter `getIntrinsicSize()`: returns the fixed `ImageSize.Px`
 * directly when non-null, otherwise reads the loaded inner `Painter.getIntrinsicSize()`.
 */
private val FIXED_PAINTER_SIZE_RETURN_OPCODES = listOf(
    Opcode.IGET_WIDE,
    Opcode.RETURN_WIDE,
    Opcode.CHECK_CAST,
    Opcode.INVOKE_VIRTUAL,
    Opcode.MOVE_RESULT_OBJECT,
    Opcode.CHECK_CAST,
    Opcode.INVOKE_VIRTUAL
)

private const val COMPOSE_SIZE_UNSPECIFIED = 0x7FC00000_7FC00000L

/**
 * Fits the loaded drawable's aspect ratio inside the fixed `ImageSize.Px` reported by Reddit's
 * two async Compose painters, preventing tall uncropped images (whose decode height was clamped
 * to 4096px or the window height) from being vertically squished.
 */
private fun preserveLoadedPainterAspectRatio() {
    val painterMatches = AsyncPainterOnDrawFingerprint.matchAll()
    if (painterMatches.size != 2) {
        throw PatchException("Expected 2 async image painter classes, found ${painterMatches.size}")
    }
    painterMatches.forEach { match ->
        val sizeUnspecified = literal(COMPOSE_SIZE_UNSPECIFIED)
        val intrinsicSizeMethod = match.classDef.methods.singleOrNull { method ->
            method.parameterTypes.isEmpty() &&
                method.returnType == "J" &&
                method.implementation?.instructions?.any { sizeUnspecified.matches(method, it) } == true
        } ?: throw PatchException(
            "Could not find getIntrinsicSize() in ${match.originalClassDef.type}"
        )
        intrinsicSizeMethod.hookFixedSizeIntrinsicReturn()
    }
}

private fun MutableMethod.hookFixedSizeIntrinsicReturn() {
    val patternSize = FIXED_PAINTER_SIZE_RETURN_OPCODES.size
    val igetIndex = (0..instructions.size - patternSize).singleOrNull { start ->
        FIXED_PAINTER_SIZE_RETURN_OPCODES.indices.all { offset ->
            instructions[start + offset].opcode == FIXED_PAINTER_SIZE_RETURN_OPCODES[offset]
        }
    } ?: throw PatchException("Could not find fixed intrinsic size return in $definingClass->$name")

    val igetWide = getInstruction<TwoRegisterInstruction>(igetIndex)
    val sizeReg = igetWide.registerB
    val sizeField = igetWide.getReference<FieldReference>()
        ?: throw PatchException("Missing Size field reference in $definingClass->$name")
    val stateCast = getInstruction<OneRegisterInstruction>(igetIndex + 2)
    val stateReg = stateCast.registerA
    val stateType = stateCast.getReference<TypeReference>()
        ?: throw PatchException("Missing painter state type in $definingClass->$name")
    val getValueRef = getInstruction(igetIndex + 3).getReference<MethodReference>()
        ?: throw PatchException("Missing getValue() reference in $definingClass->$name")
    val painterType = getInstruction(igetIndex + 5).getReference<TypeReference>()
        ?: throw PatchException("Missing Painter type in $definingClass->$name")
    val intrinsicSizeRef = getInstruction(igetIndex + 6).getReference<MethodReference>()
        ?: throw PatchException("Missing Painter.getIntrinsicSize() in $definingClass->$name")

    val registerCount = implementation?.registerCount ?: 0
    if (registerCount < 7 || stateReg >= 16 || sizeReg >= 16 || sizeReg in 0..4 || stateReg == 4) {
        throw PatchException(
            "Unexpected registers in $definingClass->$name (count=$registerCount, state=v$stateReg, size=v$sizeReg)"
        )
    }

    addInstructions(
        igetIndex,
        """
            invoke-static { }, $EXTENSION_CLASS->shouldUseAspectRatioSizing()Z
            move-result v4
            if-eqz v4, :return_requested
            check-cast v$stateReg, $stateType
            invoke-virtual { v$stateReg }, $getValueRef
            move-result-object v2
            if-eqz v2, :return_requested
            check-cast v2, $painterType
            invoke-virtual { v2 }, $intrinsicSizeRef
            move-result-wide v2
            iget-wide v0, v$sizeReg, $sizeField
            invoke-static { v0, v1, v2, v3 }, $EXTENSION_CLASS->getPainterIntrinsicSize(JJ)J
            move-result-wide v0
            return-wide v0
        """,
        ExternalLabel("return_requested", getInstruction(igetIndex))
    )
}
