/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/3516
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.layout.fullwidth

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.util.returnEarly
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.patches.reddit.misc.version.is_2026_24_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_36_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_38_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_40_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_41_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_43_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_46_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_49_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_50_0_or_greater
import app.morphe.patches.reddit.misc.version.versionCheckPatch
import app.morphe.patches.reddit.shared.Constants.COMPATIBILITY_REDDIT
import app.morphe.util.findInstructionIndicesReversedOrThrow
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import java.util.logging.Logger

private const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/FullWidthFeedMediaPatch;"

private const val EXTENSION_POST_CONTENT_PROPS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/FullWidthFeedMediaPatch$PostContentProps;"

private const val EXTENSION_VIDEO_CONTENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/FullWidthFeedMediaPatch$VideoContent;"

@Suppress("unused")
val fullWidthFeedMediaPatch = patch(
    name = "Full width feed media",
    description = "Adds an option to show images and videos edge to edge in the feed and post details, " +
            "without side padding and rounded corners."
) {
    compatibleWith(COMPATIBILITY_REDDIT)

    dependsOn(settingsPatch, versionCheckPatch)

    execute {
        if (!is_2026_24_0_or_greater) {
            return@execute Logger.getLogger(this::class.java.name).warning(
                "'Full width feed media' requires Reddit 2026.24.0+"
            )
        }

        // Find which boolean getter of the feed post style is 'mediaInsetEnabled'.
        // On versions that support keeping rounded corners, side padding is stripped
        // separately below so this flag only controls whether corners stay rounded.
        val styleClass = FeedPostStyleToStringFingerprint.classDef
        val insetGetterName = MediaInsetGetterFingerprint.method.name

        feedPostStyleMediaInsetFingerprint(
            styleClass.superclass!!, insetGetterName
        ).matchAll().forEach { match ->
            match.method.apply {
                findInstructionIndicesReversedOrThrow(Opcode.RETURN).forEach { index ->
                    val register = getInstruction<OneRegisterInstruction>(index).registerA
                    addInstructions(
                        index,
                        """
                            invoke-static { v$register }, $EXTENSION_CLASS->isMediaShapeEnabled(Z)Z
                            move-result v$register
                        """
                    )
                }
            }
        }

        // Media height is computed from the screen width minus the inset padding, regardless of
        // the post style. Without the padding the media is wider, so it must be taller to keep
        // its aspect ratio instead of being cropped.
        listOf(
            FeedImageSizeFingerprint,
            FeedImageMaxHeightFingerprint,
            FeedVideoHeightFingerprint,
            FeedGalleryHeightFingerprint
        ).forEach(Fingerprint::overrideMediaInset)

        // Only verified against Reddit 2026.40.0 for now; leave other versions untouched.
        // Runs before YouTubeVideoSectionContentFingerprint replaces the shared shape call
        // that FeedGalleryInsetFingerprint references.
        if (is_2026_40_0_or_greater && !is_2026_41_0_or_greater) {
            splitMediaPaddingFromCorners()
        }

        // YouTube videos in the feed are inset by their own flag and padding.
        YouTubeVideoSectionToStringFingerprint.let { toString ->
            val sectionClass = toString.classDef.type
            val insetField = toString.instructionMatches.last().fieldReference

            YouTubeVideoSectionConstructorFingerprint.let { constructor ->
                val index = constructor.instructionMatches.first().index
                val register = constructor.method.getInstruction<TwoRegisterInstruction>(index).registerA
                constructor.method.addInstructions(
                    index,
                    """
                        invoke-static { v$register }, $EXTENSION_CLASS->isMediaInsetEnabled(Z)Z
                        move-result v$register
                    """
                )
            }

            YouTubeVideoSectionContentFingerprint.let { content ->
                content.method.apply {
                    // Inset used for the height. Patched first, since it is after the other changes.
                    val insetIndex = content.instructionMatches[4].index + 1
                    val insetRegister = getInstruction<OneRegisterInstruction>(insetIndex).registerA
                    addInstructions(
                        insetIndex + 1,
                        """
                            invoke-static { v$insetRegister }, $EXTENSION_CLASS->getMediaInset(I)I
                            move-result v$insetRegister
                        """
                    )

                    // Both the video and its container are clipped.
                    val shapeMethod = content.instructionMatches[2]
                        .methodReference
                    findInstructionIndicesReversedOrThrow(
                        methodCall(reference = shapeMethod)
                    ).forEach { shapeIndex ->
                        val shapeRegister = getInstruction<FiveRegisterInstruction>(shapeIndex).registerC
                        val resultRegister = getInstruction<OneRegisterInstruction>(shapeIndex + 1).registerA
                        addInstruction(shapeIndex + 2, "check-cast v$resultRegister, ${shapeMethod.returnType}")
                        replaceInstruction(
                            shapeIndex,
                            "invoke-static { v$shapeRegister }, " +
                                    "$EXTENSION_CLASS->applyMediaShape(Ljava/lang/Object;)Ljava/lang/Object;"
                        )
                    }
                    ApplyOriginalMediaShapeFingerprint.method.addInstructions(
                        0,
                        """
                            check-cast p0, ${shapeMethod.parameterTypes.first()}
                            invoke-static { p0 }, $shapeMethod
                            move-result-object p0
                            return-object p0
                        """
                    )

                    val paddingIndex = content.instructionMatches.first().index
                    val paddingRegister = getInstruction<OneRegisterInstruction>(paddingIndex).registerA
                    addInstructions(
                        paddingIndex + 1,
                        """
                            invoke-static { v$paddingRegister }, $EXTENSION_CLASS->getMediaSidePadding(F)F
                            move-result v$paddingRegister
                        """
                    )
                }
            }
        }

        // Images in the post details (and modern feed image component) are inset by their own flag.
        val imageInsetField = PostImagePropsToStringFingerprint.instructionMatches.last().fieldReference
        PostImagePropsConstructorFingerprint.matchAll().forEach { match ->
            match.method.apply {
                findInstructionIndicesReversedOrThrow(
                    fieldAccess(imageInsetField, Opcode.IPUT_BOOLEAN)
                ).forEach { index ->
                    val register = getInstruction<TwoRegisterInstruction>(index).registerA
                    addInstructions(
                        index,
                        """
                            invoke-static { v$register }, $EXTENSION_CLASS->isMediaShapeEnabled(Z)Z
                            move-result v$register
                        """
                    )
                }
            }
        }

        // Post details. Older versions keep the padding there.
        if (is_2026_38_0_or_greater) {
            // Videos are padded by the post content around them.
            PostContentPropsToStringFingerprint.let {
                it.classDef.addPatchInterface(
                    EXTENSION_POST_CONTENT_PROPS_INTERFACE,
                    "patch_getPostContent",
                    it.instructionMatches.last().fieldReference
                )
            }
            GifAndVideoContentToStringFingerprint.classDef.interfaces.add(EXTENSION_VIDEO_CONTENT_INTERFACE)

            val postContentLambdaConstructorFingerprint = if (is_2026_49_0_or_greater) {
                PostContentLambdaConstructorFingerprint
            } else if (is_2026_46_0_or_greater) {
                PostContentLambdaConstructor_2026_46_Fingerprint
            } else {
                PostContentLambdaConstructorLegacyFingerprint
            }

            postContentLambdaConstructorFingerprint.method.addInstructions(
                0,
                """
                    invoke-static { p5, p1 }, $EXTENSION_CLASS->isPostContentInset(ZLjava/lang/Object;)Z
                    move-result p5
                """
            )

            // Shown at a precomputed size, for the padded width.
            // The method has many registers, so the parameter registers can be too high for move-result.
            PostDetailVideoFingerprint.method.apply {
                addInstructions(
                    0,
                    """
                        invoke-static { p2, p3 }, $EXTENSION_CLASS->getPostVideoHeight(II)I
                        move-result v0
                        move/16 p3, v0
                        invoke-static { p2 }, $EXTENSION_CLASS->getPostVideoWidth(I)I
                        move-result v0
                        move/16 p2, v0
                        invoke-static { p14 }, $EXTENSION_CLASS->isMediaInsetEnabled(Z)Z
                        move-result v0
                        move/16 p14, v0
                    """
                )
            }

            // Embedded videos in the post details.
            PostDetailEmbedVideoFingerprint.let { embed ->
                embed.method.apply {
                    // The result usually replaces the unclipped modifier in the same register,
                    // so the call itself is replaced.
                    val shapeMatch = embed.instructionMatches.last()
                    val shapeIndex = shapeMatch.index
                    val shapeMethod = shapeMatch.methodReference
                    val shapeRegisters = shapeMatch.instruction.registersUsed
                    val resultRegister = getInstruction<OneRegisterInstruction>(shapeIndex + 1).registerA
                    addInstruction(shapeIndex + 2, "check-cast v$resultRegister, ${shapeMethod.returnType}")
                    replaceInstruction(
                        shapeIndex,
                        "invoke-static { ${shapeRegisters.joinToString { "v$it" }} }, " +
                                "$EXTENSION_CLASS->applyEmbedMediaShape(" +
                                "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"
                    )
                    ApplyOriginalEmbedMediaShapeFingerprint.method.addInstructions(
                        0,
                        """
                            check-cast p0, ${shapeMethod.parameterTypes[0]}
                            check-cast p1, ${shapeMethod.parameterTypes[1]}
                            check-cast p2, ${shapeMethod.parameterTypes[2]}
                            invoke-static { p0, p1, p2 }, $shapeMethod
                            move-result-object p0
                            return-object p0
                        """
                    )

                    // Used for both the size and the padding.
                    overridePostDetailHorizontalPadding()
                }
            }
        }

        if (is_2026_36_0_or_greater) {
            // Galleries in the post details. Same register limits as videos.
            // 2026.49.0 removed a parameter before the inset parameter.
            val insetRegister = if (is_2026_49_0_or_greater) "p12" else "p13"
            val postDetailGalleryFingerprint = if (is_2026_50_0_or_greater) {
                PostDetailGalleryFingerprint
            } else if (is_2026_49_0_or_greater) {
                PostDetailGallery_2026_49_Fingerprint
            } else if (is_2026_43_0_or_greater) {
                PostDetailGallery_2026_43_Fingerprint
            } else {
                PostDetailGalleryLegacyFingerprint
            }

            postDetailGalleryFingerprint.method.addInstructions(
                0,
                """
                    invoke-static/range { $insetRegister .. $insetRegister }, $EXTENSION_CLASS->isMediaShapeEnabled(Z)Z
                    move-result v0
                    move/16 $insetRegister, v0
                """
            )
        }

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

/**
 * Strips side padding and fixed inset widths directly at each media composable so that
 * Reddit's combined inset flags can stay enabled to preserve rounded corners (and their
 * thin outline) when the user turns on "Rounded corners".
 *
 * Media that was never inset (such as theater cards, search cards, and crosspost galleries)
 * keeps its original flag and stays unrounded. Post detail videos already keep their shape
 * because their padding and sizing are hooked separately.
 */
private fun splitMediaPaddingFromCorners() {
    removePostImageSidePadding()
    // Match FeedVideoInsetFingerprint before mutating FeedGalleryInsetFingerprint's method,
    // because it references the Modifier.width call matched there.
    removeFeedVideoInset()
    removeFeedGalleryInset()
    removePostDetailGallerySidePadding()
    IsRoundedCornersSupportedFingerprint.method.returnEarly(true)
}

/**
 * Removes horizontal padding from single images in the feed and post details, keeps feed
 * image overlay badges aligned with the image edge, and zeroes the legacy image width inset.
 */
private fun removePostImageSidePadding() {
    PostImageComponentPaddingFingerprint.let { fingerprint ->
        fingerprint.method.apply {
            val index = fingerprint.instructionMatches[PostImageComponentPaddingFingerprint.APPLY_INSET_MATCH].index
            val register = getInstruction<TwoRegisterInstruction>(index).registerA
            addInstructions(
                index + 1,
                """
                    invoke-static { v$register }, $EXTENSION_CLASS->isMediaInsetEnabled(Z)Z
                    move-result v$register
                """
            )
        }
    }

    FeedImageOverlayPaddingFingerprint.let { fingerprint ->
        val paddingIndex = fingerprint.instructionMatches[FeedImageOverlayPaddingFingerprint.PADDING_MATCH].index
        fingerprint.method.overrideSidePaddingLiteral(paddingIndex)
    }

    LegacyFeedImageFingerprint.let { fingerprint ->
        val insetIndex = fingerprint.instructionMatches[LegacyFeedImageFingerprint.INSET_DP_MATCH].index
        fingerprint.method.overrideSidePaddingLiteral(insetIndex)
    }
}

/**
 * Keeps feed videos at full width with aspect-ratio sizing when full width media is enabled,
 * while leaving their later rounded-corner and pinch-to-peek shape checks intact.
 */
private fun removeFeedVideoInset() {
    FeedVideoInsetFingerprint.let { fingerprint ->
        val matches = fingerprint.instructionMatches
        val insetDpIndex = matches[FeedVideoInsetFingerprint.INSET_DP_MATCH].index
        val insetWidthIndex = matches[FeedVideoInsetFingerprint.INSET_WIDTH_MATCH].index
        val fullWidthBranchIndex = matches[FeedVideoInsetFingerprint.FULL_WIDTH_BRANCH_MATCH].index
        val aspectRatioGuardIndex = matches[FeedVideoInsetFingerprint.ASPECT_RATIO_GUARD_MATCH].index

        // Patch in reverse instruction order so earlier indices stay valid.
        fingerprint.method.apply {
            skipWhenFullWidth(fromIndex = aspectRatioGuardIndex, targetIndex = aspectRatioGuardIndex + 1)
            skipWhenFullWidth(fromIndex = insetWidthIndex, targetIndex = fullWidthBranchIndex)
            overrideSidePaddingLiteral(insetDpIndex)
        }
    }
}

/**
 * Removes the 32dp height-calculation inset from feed gallery sections and skips the fixed
 * inset width on the gallery composable while leaving its rounded-corner modifier intact.
 */
private fun removeFeedGalleryInset() {
    listOf(
        FeedGallerySectionContentFingerprint,
        FeedGalleryWithFooterSectionContentFingerprint
    ).forEach(Fingerprint::overrideMediaInset)

    FeedGalleryInsetFingerprint.let { fingerprint ->
        val matches = fingerprint.instructionMatches
        val regularWidthIndex = matches[FeedGalleryInsetFingerprint.REGULAR_WIDTH_MATCH].index
        val crosspostWidthIndex = matches[FeedGalleryInsetFingerprint.CROSSPOST_WIDTH_MATCH].index

        // Each Modifier.width call writes back to the same modifier register via move-result-object.
        // Patch in reverse instruction order so earlier indices stay valid.
        fingerprint.method.apply {
            skipWhenFullWidth(fromIndex = crosspostWidthIndex, targetIndex = crosspostWidthIndex + 2)
            skipWhenFullWidth(fromIndex = regularWidthIndex, targetIndex = regularWidthIndex + 2)
        }
    }
}

/**
 * Zeroes the horizontal padding used for both sizing and layout of post detail galleries,
 * while leaving the gallery modifier lambda's rounded-corner call intact.
 */
private fun removePostDetailGallerySidePadding() {
    PostDetailGalleryLegacyFingerprint.method.overridePostDetailHorizontalPadding()
    PostDetailGalleryModifierFingerprint.method.overridePostDetailHorizontalPadding()
}

/**
 * Passes the pixel result of a matched `32.dp.roundToPx()` inset conversion (from
 * `mediaInsetFilters`) through `getMediaInset`.
 */
private fun Fingerprint.overrideMediaInset() {
    method.apply {
        val index = instructionMatches[1].index + 1
        val register = getInstruction<OneRegisterInstruction>(index).registerA
        addInstructions(
            index + 1,
            """
                invoke-static { v$register }, $EXTENSION_CLASS->getMediaInset(I)I
                move-result v$register
            """
        )
    }
}

/**
 * Passes the dp float constant loaded at [literalIndex] through `getMediaSidePadding`.
 */
private fun MutableMethod.overrideSidePaddingLiteral(literalIndex: Int) {
    val register = getInstruction<OneRegisterInstruction>(literalIndex).registerA
    addInstructions(
        literalIndex + 1,
        """
            invoke-static { v$register }, $EXTENSION_CLASS->getMediaSidePadding(F)F
            move-result v$register
        """
    )
}

/**
 * Passes every `PostDetailStyle.HorizontalPadding.getSize()` result in this method through
 * `getMediaSidePadding`.
 */
private fun MutableMethod.overridePostDetailHorizontalPadding() {
    findInstructionIndicesReversedOrThrow(postDetailHorizontalPaddingFilter()).forEach { index ->
        val register = getInstruction<OneRegisterInstruction>(index + 1).registerA
        addInstructions(
            index + 2,
            """
                invoke-static { v$register }, $EXTENSION_CLASS->getMediaSidePadding(F)F
                move-result v$register
            """
        )
    }
}

/**
 * Jumps from [fromIndex] to [targetIndex] whenever full width feed media is enabled.
 */
private fun MutableMethod.skipWhenFullWidth(fromIndex: Int, targetIndex: Int) {
    addInstructionsAtControlFlowLabel(
        fromIndex,
        """
            invoke-static { }, $EXTENSION_CLASS->isFullWidthEnabled()Z
            move-result t0
            if-nez t0, :skip_inset
        """,
        ExternalLabel("skip_inset", getInstruction(targetIndex))
    )
}
