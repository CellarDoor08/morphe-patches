/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.layout.onecard

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.morphe.patcher.util.addPatchInterface
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.registersUsed
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.patches.reddit.layout.autoscroll.MainActivityOnPauseFingerprint
import app.morphe.patches.reddit.layout.autoscroll.MainActivityOnResumeFingerprint
import app.morphe.patches.reddit.layout.autoscroll.PostDetailPagerInflateFingerprint
import app.morphe.patches.reddit.layout.autoscroll.ScreenAttachFingerprint
import app.morphe.patches.reddit.layout.autoscroll.ScreenDetachFingerprint
import app.morphe.patches.reddit.layout.bottombar.disableBottomBarAutoHidePatch
import app.morphe.patches.reddit.layout.feedcards.roundedPostCardsPatch
import app.morphe.patches.reddit.layout.flair.FeedPostSectionConstructorFingerprint
import app.morphe.patches.reddit.layout.flair.FeedPostSectionToStringFingerprint
import app.morphe.patches.reddit.layout.flair.FeedPostTitleSectionToStringFingerprint
import app.morphe.patches.reddit.layout.flair.PostFlairsElementMapperFingerprint
import app.morphe.patches.reddit.layout.flair.PostFlairsSectionToStringFingerprint
import app.morphe.patches.reddit.layout.fullwidth.FeedGalleryWithFooterSectionContentFingerprint
import app.morphe.patches.reddit.layout.fullwidth.fullWidthFeedMediaPatch
import app.morphe.patches.reddit.layout.mediaheight.feedMediaMaxHeightPatch
import app.morphe.patches.reddit.layout.post.PostActionBarRowFingerprint
import app.morphe.patches.reddit.layout.post.customizePostLayoutPatch
import app.morphe.patches.reddit.layout.postbuttons.ActionBarButtonFingerprint
import app.morphe.patches.reddit.layout.postbuttons.ActionBarVoteButtonsFingerprint
import app.morphe.patches.reddit.layout.postbuttons.ActionBarVoteStateToStringFingerprint
import app.morphe.patches.reddit.layout.postbuttons.PostFooterFingerprint
import app.morphe.patches.reddit.layout.postbuttons.hidePostButtonsPatch
import app.morphe.patches.reddit.layout.posttext.PreviewTextSectionToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.RichTextSectionToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.showPostTextInFeedPatch
import app.morphe.patches.reddit.layout.quickbuttons.quickButtonsPatch
import app.morphe.patches.reddit.layout.snapscroll.snapFeedScrollPatch
import app.morphe.patches.reddit.layout.statusbar.seeThroughStatusBarPatch
import app.morphe.patches.reddit.layout.volumekeys.FeedVisibleItemsFingerprint
import app.morphe.patches.reddit.layout.volumekeys.LazyListRequestScrollToItemFingerprint
import app.morphe.patches.reddit.layout.volumekeys.volumeKeyNavigationPatch
import app.morphe.patches.reddit.misc.compose.WeightElementFingerprint
import app.morphe.patches.reddit.misc.compose.composePatch
import app.morphe.patches.reddit.misc.compose.modifierType
import app.morphe.patches.reddit.misc.feed.feedHookPatch
import app.morphe.patches.reddit.misc.settings.settingsPatch
import app.morphe.patches.reddit.misc.version.is_2026_40_0_or_greater
import app.morphe.patches.reddit.misc.version.is_2026_41_0_or_greater
import app.morphe.patches.reddit.misc.version.versionCheckPatch
import app.morphe.patches.reddit.shared.Constants.COMPATIBILITY_REDDIT
import app.morphe.util.indexOfFirstInstructionOrThrow
import app.morphe.util.setExtensionIsPatchIncluded
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import java.util.logging.Logger

private const val ROUNDED_CARDS_EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/RoundedPostCardsPatch;"
private const val HIDE_POST_BUTTONS_EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/HidePostButtonsPatch;"
private const val ONE_CARD_MODIFIER_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$OneCardModifier;"
private const val BALANCED_ARRANGEMENT_CLASS =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$BalancedArrangement;"
private const val BOOK_SPREAD_POLICY_CLASS =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$BookSpreadMeasurePolicy;"
private const val MEASURE_SCOPE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$MeasureScopeAccess;"
private const val MEASURABLE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$MeasurableAccess;"
private const val PLACEABLE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$PlaceableAccess;"
private const val PLACEMENT_SCOPE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$PlacementScopeAccess;"
private const val MEASURE_POLICY_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardBookSpread$MeasurePolicyAccess;"
private const val LAZY_LIST_INFO_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$LazyListInfo;"
private const val POST_SECTION_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$PostSectionAccess;"
private const val MEDIA_SIZE_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$MediaSize;"
private const val MEDIA_SOURCE_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$MediaSource;"
private const val IMAGE_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$ImageSection;"
private const val IMAGE_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$ImageElement;"
private const val VIDEO_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$VideoSection;"
private const val VIDEO_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$VideoElement;"
private const val GALLERY_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$GallerySection;"
private const val GALLERY_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$GalleryElement;"
private const val GALLERY_PAGE_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$GalleryPage;"
private const val YOUTUBE_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$YouTubeSection;"
private const val MEDIA_LINK_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$MediaLinkSection;"
private const val MEDIA_LINK_ELEMENT_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$MediaLinkElement;"
private const val HEADER_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$HeaderSection;"
private const val TITLE_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$TitleSection;"
private const val FLAIR_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$FlairSection;"
private const val BODY_TEXT_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$BodyTextSection;"
private const val FOOTER_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$FooterSection;"
private const val AWARDS_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$AwardsSection;"
private const val FLEX_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$FlexSection;"
private const val LINK_CARD_SECTION_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$LinkCardSection;"
private const val SECTION_WRAPPER_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$SectionWrapper;"
private const val VOTE_STATE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$VoteStateAccess;"
private const val TEXT_STYLE_ACCESS_INTERFACE =
    $$"Lapp/morphe/extension/reddit/patches/OneCardFeedPatch$TextStyleAccess;"

private const val ACTION_BUTTON_APPEARANCE_CLASS =
    "Lcom/reddit/ui/compose/ds/ContentActionButtonAppearance;"
private const val VOTE_BUTTON_APPEARANCE_CLASS =
    "Lcom/reddit/ui/compose/ds/VoteButtonGroupAppearance;"
private const val VIDEO_RESIZE_MODE_CLASS =
    "Lcom/reddit/videoplayer/player/RedditPlayerResizeMode;"

@Suppress("unused")
val oneCardFeedPatch = patch(
    name = "One card feed",
    description = "Adds an option to show one full post per screen in a minimal layout with " +
        "uncropped media, rounded glass-edged glow, bare buttons, and Previous/Next controls. " +
        "This patch works with Reddit 2026.40.0."
) {
    compatibleWith(COMPATIBILITY_REDDIT)

    dependsOn(
        settingsPatch,
        versionCheckPatch,
        composePatch,
        feedHookPatch,
        disableBottomBarAutoHidePatch,
        roundedPostCardsPatch,
        feedMediaMaxHeightPatch,
        fullWidthFeedMediaPatch,
        volumeKeyNavigationPatch,
        snapFeedScrollPatch,
        seeThroughStatusBarPatch,
        showPostTextInFeedPatch,
        customizePostLayoutPatch,
        hidePostButtonsPatch,
        quickButtonsPatch
    )

    execute {
        // Only verified against Reddit 2026.40.0 for now; leave other versions untouched.
        if (!is_2026_40_0_or_greater || is_2026_41_0_or_greater) {
            return@execute Logger.getLogger(this::class.java.name).warning(
                "'One card feed' only supports Reddit 2026.40.0"
            )
        }

        addComposeLayoutAccess()
        val measurePolicyType = addBookSpreadLayoutAccess()
        addLazyListInfoAccess()
        addPostSectionAndMediaAccess()
        hookFeedPostUnit(measurePolicyType)
        hookTextLineCaps()
        hookVideoResizeMode()
        hookGalleryIndicators()
        hookActionBar()
        hookSessionAuth()
        hookDockLifecycle()

        setExtensionIsPatchIncluded(EXTENSION_CLASS)
    }
}

private fun addComposeLayoutAccess() {
    val centerAlignmentField = WrapContentSizeFingerprint.instructionMatches[0].fieldReference

    mutableClassDefBy(modifierType).apply {
        addPatchInterface(
            ONE_CARD_MODIFIER_INTERFACE,
            "patch_height",
            """
                invoke-static { p0, p1 }, ${ModifierHeightFingerprint.originalMethod}
                move-result-object v0
                return-object v0
            """
        )
        addPatchInterface(
            ONE_CARD_MODIFIER_INTERFACE,
            "patch_fillMaxWidth",
            """
                const/high16 v0, 0x3f800000    # 1.0f
                invoke-static { p0, v0 }, ${ModifierFillMaxWidthFingerprint.originalMethod}
                move-result-object v0
                return-object v0
            """
        )
        addPatchInterface(
            ONE_CARD_MODIFIER_INTERFACE,
            "patch_wrapContentCenter",
            """
                sget-object v0, $centerAlignmentField
                const/4 v1, 0x0
                invoke-static { p0, v0, v1 }, ${WrapContentSizeFingerprint.originalMethod}
                move-result-object v0
                return-object v0
            """
        )
        addPatchInterface(
            ONE_CARD_MODIFIER_INTERFACE,
            "patch_aspectRatio",
            """
                const/4 v0, 0x0
                invoke-static { p1, p0, v0 }, ${ModifierAspectRatioFingerprint.originalMethod}
                move-result-object v0
                return-object v0
            """
        )
    }

    // Implement Compose Arrangement.Vertical on the extension class.
    ArrangementVerticalArrangeFingerprint.let {
        mutableClassDefBy(BALANCED_ARRANGEMENT_CLASS).addPatchInterface(
            it.classDef.type,
            it.method.name,
            """
                invoke-virtual { p0, p2, p3, p4 }, $BALANCED_ARRANGEMENT_CLASS->arrange(I[I[I)V
                return-void
            """,
            it.method.parameterTypes.map { type -> type.toString() }
        )
    }
}

/**
 * Wires the Compose measure and placement interfaces used by Book-Spread split mode, and
 * implements Compose's MeasurePolicy on BookSpreadMeasurePolicy.
 *
 * @return The obfuscated Compose MeasurePolicy interface descriptor.
 */
private fun addBookSpreadLayoutAccess(): String {
    val columnMeasure = ColumnMeasurePolicyMeasureFingerprint.originalMethod
    val measureScopeType = columnMeasure.parameterTypes[0].toString()
    val measureResultType = columnMeasure.returnType
    val maxHeightMethod = ColumnMeasurePolicyMeasureFingerprint.instructionMatches[2].methodReference
    val maxWidthMethod = ColumnMeasurePolicyMeasureFingerprint.instructionMatches[3].methodReference

    val measurePolicyType = ColumnMeasurePolicyMeasureFingerprint.originalClassDef.interfaces.firstOrNull { iface ->
        classDefBy(iface).methods.any {
            it.name == columnMeasure.name && it.parameterTypes == columnMeasure.parameterTypes
        }
    } ?: throw PatchException("Could not find Compose MeasurePolicy interface")

    val placeHelper = ColumnMeasurePolicyPlaceHelperFingerprint
    val placeableType = placeHelper.originalMethod.parameterTypes[0].toString().removePrefix("[")
    val placementLambdaType = placeHelper.instructionMatches[0].instruction.getReference<TypeReference>()?.type
        ?: throw PatchException("Could not find ColumnMeasurePolicy placement lambda type")
    val measureScopeLayoutMethod = placeHelper.instructionMatches[1].methodReference
    val createConstraintsMethod = ColumnMeasurePolicyCreateConstraintsFingerprint.instructionMatches[0].methodReference
    val measurableMeasureMethod = MeasurableMeasureFingerprint.originalMethod

    val placementScopePlaceMethod = classDefBy(placementLambdaType).methods
        .asSequence()
        .filter { it.name == "invoke" }
        .flatMap { it.implementation?.instructions?.asSequence().orEmpty() }
        .mapNotNull { instruction ->
            if (instruction.opcode != Opcode.INVOKE_STATIC) return@mapNotNull null
            instruction.getReference<MethodReference>()?.takeIf { ref ->
                ref.returnType == "V" &&
                    ref.parameterTypes.size == 4 &&
                    ref.parameterTypes[1].toString() == placeableType &&
                    ref.parameterTypes[2].toString() == "I" &&
                    ref.parameterTypes[3].toString() == "I"
            }
        }
        .firstOrNull()
        ?: throw PatchException("Could not find Placeable.PlacementScope.place helper")
    val placementScopeType = placementScopePlaceMethod.definingClass

    val placeableIntFields = classDefBy(placeableType).instanceFields.filter { it.type == "I" }
    if (placeableIntFields.size < 2) {
        throw PatchException("Expected width and height int fields on $placeableType, found ${placeableIntFields.size}")
    }
    val widthField = placeableIntFields[0]
    val heightField = placeableIntFields[1]

    mutableClassDefBy(measureScopeType).addPatchInterface(
        MEASURE_SCOPE_ACCESS_INTERFACE,
        "patch_layout",
        """
            invoke-static { p0, p1, p2, p3 }, $measureScopeLayoutMethod
            move-result-object v0
            return-object v0
        """
    )

    mutableClassDefBy(MeasurableMeasureFingerprint.originalClassDef.type).addPatchInterface(
        MEASURABLE_ACCESS_INTERFACE,
        "patch_measure",
        """
            invoke-static { p1, p2, p3, p4 }, $createConstraintsMethod
            move-result-wide v0
            invoke-interface { p0, v0, v1 }, $measurableMeasureMethod
            move-result-object v0
            check-cast v0, $PLACEABLE_ACCESS_INTERFACE
            return-object v0
        """
    )

    mutableClassDefBy(placeableType).apply {
        addPatchInterface(PLACEABLE_ACCESS_INTERFACE, "patch_getWidth", widthField)
        addPatchInterface(PLACEABLE_ACCESS_INTERFACE, "patch_getHeight", heightField)
    }

    mutableClassDefBy(placementScopeType).addPatchInterface(
        PLACEMENT_SCOPE_ACCESS_INTERFACE,
        "patch_place",
        """
            check-cast p1, $placeableType
            invoke-static { p0, p1, p2, p3 }, $placementScopePlaceMethod
            return-void
        """
    )

    // Attach fallback access to ColumnMeasurePolicy itself so the MeasurePolicy interface stays untouched.
    mutableClassDefBy(ColumnMeasurePolicyMeasureFingerprint.originalClassDef.type).addPatchInterface(
        MEASURE_POLICY_ACCESS_INTERFACE,
        "patch_measure",
        """
            check-cast p1, $measureScopeType
            invoke-virtual { p0, p1, p2, p3, p4 }, $columnMeasure
            move-result-object v0
            return-object v0
        """
    )

    mutableClassDefBy(BOOK_SPREAD_POLICY_CLASS).addPatchInterface(
        measurePolicyType,
        columnMeasure.name,
        """
            move-object/from16 v0, p0
            move-object/from16 v1, p1
            move-object/from16 v2, p2
            move-wide/from16 v3, p3
            invoke-static { v3, v4 }, $maxWidthMethod
            move-result v5
            invoke-static { v3, v4 }, $maxHeightMethod
            move-result v6
            invoke-virtual/range { v0 .. v6 }, $BOOK_SPREAD_POLICY_CLASS->measure(Ljava/lang/Object;Ljava/util/List;JII)Ljava/lang/Object;
            move-result-object v0
            check-cast v0, $measureResultType
            return-object v0
        """,
        columnMeasure.parameterTypes.map { type -> type.toString() }
    )

    return measurePolicyType
}

private fun addLazyListInfoAccess() {
    val layoutInfoMethod = FeedVisibleItemsFingerprint.instructionMatches[3].methodReference
    val viewportEndField = LazyListMeasureResultConstructorFingerprint.instructionMatches[1].fieldReference
    val totalItemsField = LazyListMeasureResultConstructorFingerprint.instructionMatches[2].fieldReference
    val layoutInfoClass = viewportEndField.definingClass

    LazyListRequestScrollToItemFingerprint.classDef.apply {
        addPatchInterface(
            LAZY_LIST_INFO_INTERFACE,
            "patch_getViewportEnd",
            """
                invoke-virtual { p0 }, $layoutInfoMethod
                move-result-object v0
                check-cast v0, $layoutInfoClass
                iget v0, v0, $viewportEndField
                return v0
            """
        )
        addPatchInterface(
            LAZY_LIST_INFO_INTERFACE,
            "patch_getTotalItemsCount",
            """
                invoke-virtual { p0 }, $layoutInfoMethod
                move-result-object v0
                check-cast v0, $layoutInfoClass
                iget v0, v0, $totalItemsField
                return v0
            """
        )
    }
}

private fun addPostSectionAndMediaAccess() {
    val (linkIdField, sectionsField) =
        FeedPostSectionConstructorFingerprint.instructionMatches.map { it.fieldReference }
    val persistentListOfMethod = PostFlairsElementMapperFingerprint.instructionMatches[1].methodReference

    FeedPostSectionToStringFingerprint.classDef.apply {
        addPatchInterface(POST_SECTION_ACCESS_INTERFACE, "patch_getOneCardLinkId", linkIdField)
        addPatchInterface(POST_SECTION_ACCESS_INTERFACE, "patch_getOneCardSections", sectionsField)
        addPatchInterface(
            POST_SECTION_ACCESS_INTERFACE,
            "patch_setOneCardSections",
            """
                invoke-static { p1 }, $persistentListOfMethod
                move-result-object v0
                iput-object v0, p0, $sectionsField
                return-void
            """
        )
    }

    // Shared media size and source models.
    MediaSizeConstructorFingerprint.let {
        it.classDef.addPatchInterface(MEDIA_SIZE_INTERFACE, "patch_getWidth", it.instructionMatches[0].fieldReference)
        it.classDef.addPatchInterface(MEDIA_SIZE_INTERFACE, "patch_getHeight", it.instructionMatches[1].fieldReference)
    }
    CellMediaSourceElementToStringFingerprint.let {
        it.classDef.addPatchInterface(MEDIA_SOURCE_INTERFACE, "patch_getSize", it.instructionMatches[2].fieldReference)
    }

    // Image posts.
    PostSelfImageElementToStringFingerprint.let {
        it.classDef.addPatchInterface(IMAGE_ELEMENT_INTERFACE, "patch_getPreview", it.instructionMatches[2].fieldReference)
        it.classDef.addPatchInterface(
            IMAGE_ELEMENT_INTERFACE,
            "patch_getTranslatedPreview",
            it.instructionMatches[4].fieldReference
        )
        it.classDef.addPatchInterface(
            IMAGE_ELEMENT_INTERFACE,
            "patch_isShowTranslation",
            it.instructionMatches[6].fieldReference
        )
    }
    ImageSectionDataFieldFingerprint.let {
        it.classDef.addPatchInterface(IMAGE_SECTION_INTERFACE, "patch_getImageData", it.instructionMatches[0].fieldReference)
    }

    // Video and GIF posts.
    VideoElementToStringFingerprint.let {
        it.classDef.addPatchInterface(VIDEO_ELEMENT_INTERFACE, "patch_getPreview", it.instructionMatches[2].fieldReference)
        it.classDef.addPatchInterface(VIDEO_ELEMENT_INTERFACE, "patch_getWidth", it.instructionMatches[4].fieldReference)
        it.classDef.addPatchInterface(VIDEO_ELEMENT_INTERFACE, "patch_getHeight", it.instructionMatches[5].fieldReference)
    }
    VideoSectionDataFieldFingerprint.let {
        it.classDef.addPatchInterface(VIDEO_SECTION_INTERFACE, "patch_getVideoData", it.instructionMatches[0].fieldReference)
    }

    // Gallery posts.
    GalleryPageElementToStringFingerprint.let {
        it.classDef.addPatchInterface(
            GALLERY_PAGE_INTERFACE,
            "patch_getMediaSource",
            it.instructionMatches[1].fieldReference
        )
    }
    GalleryElementToStringFingerprint.let {
        it.classDef.addPatchInterface(GALLERY_ELEMENT_INTERFACE, "patch_getPages", it.instructionMatches[2].fieldReference)
        it.classDef.addPatchInterface(
            GALLERY_ELEMENT_INTERFACE,
            "patch_getSelectedPosition",
            it.instructionMatches[4].fieldReference
        )
    }
    GallerySectionDataFieldFingerprint.let {
        it.classDef.addPatchInterface(
            GALLERY_SECTION_INTERFACE,
            "patch_getGalleryData",
            it.instructionMatches[0].fieldReference
        )
    }

    // Embedded YouTube and media-link posts.
    YouTubeSectionSizeFieldsFingerprint.let {
        it.classDef.addPatchInterface(YOUTUBE_SECTION_INTERFACE, "patch_getWidth", it.instructionMatches[1].fieldReference)
        it.classDef.addPatchInterface(YOUTUBE_SECTION_INTERFACE, "patch_getHeight", it.instructionMatches[2].fieldReference)
    }
    PostMediaWebsiteElementToStringFingerprint.let {
        it.classDef.addPatchInterface(
            MEDIA_LINK_ELEMENT_INTERFACE,
            "patch_getPreview",
            it.instructionMatches[2].fieldReference
        )
    }
    FeedMediaContentLinkSectionToStringFingerprint.let {
        it.classDef.addPatchInterface(
            MEDIA_LINK_SECTION_INTERFACE,
            "patch_getMediaLinkData",
            it.instructionMatches[1].fieldReference
        )
    }

    // Section role markers.
    listOf(
        MetadataHeaderSectionToStringFingerprint,
        NewsFeedPostHeaderSectionToStringFingerprint,
        NewsProfileMetadataSectionToStringFingerprint,
        IndicatorsSectionToStringFingerprint,
        RichTextRecommendationContextSectionToStringFingerprint
    ).forEach { it.classDef.interfaces.add(HEADER_SECTION_INTERFACE) }

    FeedPostTitleSectionToStringFingerprint.classDef.interfaces.add(TITLE_SECTION_INTERFACE)
    PostFlairsSectionToStringFingerprint.classDef.interfaces.add(FLAIR_SECTION_INTERFACE)

    PreviewTextSectionToStringFingerprint.classDef.interfaces.add(BODY_TEXT_SECTION_INTERFACE)
    RichTextSectionToStringFingerprint.classDef.interfaces.add(BODY_TEXT_SECTION_INTERFACE)

    listOf(
        FeedPostScoreActionBarSectionToStringFingerprint,
        FeedPostScoreActionBarRedesignSectionToStringFingerprint,
        PostMetricSectionToStringFingerprint,
        ModeratorActionSectionToStringFingerprint,
        ReminderStatusBarSectionToStringFingerprint
    ).forEach { it.classDef.interfaces.add(FOOTER_SECTION_INTERFACE) }
    FeedPostAwardsBarSectionToStringFingerprint.classDef.interfaces.add(AWARDS_SECTION_INTERFACE)

    listOf(
        LinkPreviewCardSectionToStringFingerprint,
        PostTitleWithThumbnailSectionToStringFingerprint,
        TitleWithLinkedPreviewSectionToStringFingerprint,
        TitleWithThumbnailCollapsedSectionToStringFingerprint
    ).forEach { it.classDef.interfaces.add(LINK_CARD_SECTION_INTERFACE) }

    listOf(
        CrosspostSectionToStringFingerprint,
        PollSectionToStringFingerprint,
        FeedGalleryWithFooterSectionContentFingerprint,
        CustomPostSectionToStringFingerprint,
        ChromelessCustomPostSectionToStringFingerprint
    ).forEach { it.classDef.interfaces.add(FLEX_SECTION_INTERFACE) }

    QsfTrackedSectionConstructorFingerprint.let {
        it.classDef.addPatchInterface(
            SECTION_WRAPPER_INTERFACE,
            "patch_getWrappedSection",
            it.instructionMatches[0].fieldReference
        )
    }
}

/**
 * Hooks FeedPostSection's post-unit composable on the live method after RoundedPostCardsPatch has
 * already inserted its outer-card hooks, so every index stays exact.
 *
 * In One Card mode, every post takes the branch that wraps each section in its own Box inside the
 * post Column. That lets the extension size the Column to the exact visible page, balance its
 * vertical arrangement, and constrain the media Box to its original aspect ratio with zero extra
 * Compose runtime groups.
 */
private fun hookFeedPostUnit(measurePolicyType: String) {
    val postSectionType = FeedPostSectionToStringFingerprint.originalClassDef.type
    val sectionsField = FeedPostSectionConstructorFingerprint.instructionMatches[1].fieldReference
    val fillMaxWidthMethod = ModifierFillMaxWidthFingerprint.originalMethod
    val verticalArrangementType = ArrangementVerticalArrangeFingerprint.originalClassDef.type

    FeedPostSectionUnitFingerprint.method.apply {
        val outerModifierIndex = indexOfFirstInstructionOrThrow {
            val ref = getReference<MethodReference>()
            ref?.definingClass == ROUNDED_CARDS_EXTENSION_CLASS && ref.name == "getOuterModifier"
        }

        // `iget-boolean flag, this, isSubredditFeed` immediately followed by `iget-object sections, this, b`.
        val isSubredditIndex = indexOfFirstInstructionOrThrow(outerModifierIndex) {
            opcode == Opcode.IGET_BOOLEAN && getReference<FieldReference>()?.definingClass == postSectionType
        }
        val sectionsRead = getInstruction(isSubredditIndex + 1).getReference<FieldReference>()
        if (sectionsRead != sectionsField) {
            throw PatchException("Expected sections read after isSubredditFeed, found $sectionsRead")
        }
        val isSubredditInstruction = getInstruction<TwoRegisterInstruction>(isSubredditIndex)
        val flagRegister = isSubredditInstruction.registerA
        val thisRegister = isSubredditInstruction.registerB

        // Branch 1 Column modifier: Modifier.fillMaxWidth(1f).
        val columnFillIndex = indexOfFirstInstructionOrThrow(isSubredditIndex) {
            opcode == Opcode.INVOKE_STATIC && getReference<MethodReference>() == fillMaxWidthMethod
        }
        val columnModResultIndex = columnFillIndex + 1
        val columnModRegister = getInstruction<OneRegisterInstruction>(columnModResultIndex).registerA

        // Branch 1 Column measure policy: columnMeasurePolicy(verticalArrangement, horizontalAlignment, composer, changed).
        val columnPolicyIndex = indexOfFirstInstructionOrThrow(columnModResultIndex) {
            val ref = getReference<MethodReference>()
            opcode == Opcode.INVOKE_STATIC &&
                ref != null &&
                ref.parameterTypes.size == 4 &&
                ref.parameterTypes[0].toString() == verticalArrangementType
        }
        val arrangementRegister = getInstruction(columnPolicyIndex).registersUsed[0]
        val columnPolicyResultIndex = columnPolicyIndex + 1
        val columnPolicyRegister = getInstruction<OneRegisterInstruction>(columnPolicyResultIndex).registerA

        // Branch 1 section loop: `section = iterator.next()`, then `boxMod = Modifier.alpha(Modifier, alpha)`.
        val iteratorNextIndex = indexOfFirstInstructionOrThrow(columnPolicyIndex) {
            val ref = getReference<MethodReference>()
            opcode == Opcode.INVOKE_INTERFACE &&
                ref?.definingClass == "Ljava/util/Iterator;" &&
                ref.name == "next"
        }
        val sectionRegister = getInstruction<OneRegisterInstruction>(iteratorNextIndex + 1).registerA

        val alphaCallIndex = indexOfFirstInstructionOrThrow(iteratorNextIndex) {
            val ref = getReference<MethodReference>()
            opcode == Opcode.INVOKE_STATIC &&
                ref != null &&
                ref.returnType == modifierType &&
                ref.parameterTypes.map { it.toString() } == listOf(modifierType, "F")
        }
        val boxModResultIndex = alphaCallIndex + 1
        val boxModRegister = getInstruction<OneRegisterInstruction>(boxModResultIndex).registerA

        // Insert from the last index to the first so earlier indices stay valid.
        addInstructions(
            boxModResultIndex + 1,
            """
                invoke-static { v$boxModRegister, v$sectionRegister, v$thisRegister }, $EXTENSION_CLASS->getSectionBoxModifier(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$boxModRegister
                check-cast v$boxModRegister, $modifierType
            """
        )

        addInstructions(
            columnPolicyResultIndex + 1,
            """
                invoke-static { v$columnPolicyRegister, v$thisRegister }, $EXTENSION_CLASS->getColumnMeasurePolicy(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$columnPolicyRegister
                check-cast v$columnPolicyRegister, $measurePolicyType
            """
        )

        addInstructionsAtControlFlowLabel(
            columnPolicyIndex,
            """
                invoke-static { v$arrangementRegister, v$thisRegister }, $EXTENSION_CLASS->getColumnArrangement(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$arrangementRegister
                check-cast v$arrangementRegister, $verticalArrangementType
            """
        )

        addInstructions(
            columnModResultIndex + 1,
            """
                invoke-static { v$columnModRegister, v$thisRegister }, $EXTENSION_CLASS->getColumnModifier(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$columnModRegister
                check-cast v$columnModRegister, $modifierType
            """
        )

        // Prepare (and idempotently reorder) sections before the sections field is read,
        // and force the per-section Box branch when One Card is active for this feed.
        addInstructions(
            isSubredditIndex + 1,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->preparePost(Ljava/lang/Object;Ljava/lang/Object;)Z
                move-result t0
                or-int v$flagRegister, v$flagRegister, t0
            """
        )

        // Mark the post unit right before RoundedPostCardsPatch's consecutive card hooks.
        addInstructionsAtControlFlowLabel(
            outerModifierIndex,
            "invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->onBeginPostUnit(Ljava/lang/Object;Ljava/lang/Object;)V"
        )
    }
}

/**
 * Exposes fontSize, lineHeight, and copy$default on Compose's TextStyle so One Card can boost
 * post title and caption/body typography on wide unfolded screens without duplicating styling.
 */
private fun addTextStyleAccess(): String {
    val copyDefaultRef = PreviewTextSectionMaxLinesFingerprint.method.implementation!!.instructions
        .firstOrNull { ins ->
            if (ins.opcode != Opcode.INVOKE_STATIC_RANGE) return@firstOrNull false
            val ref = ins.getReference<MethodReference>() ?: return@firstOrNull false
            ref.parameterTypes.size == 15 && ref.parameterTypes[0].toString() == ref.returnType
        }
        ?.getReference<MethodReference>()
        ?: throw PatchException("Failed to locate Compose TextStyle copy\$default method")

    val textStyleType = copyDefaultRef.definingClass
    val textStyleClass = mutableClassDefBy(textStyleType)
    val copyDefaultMethod = textStyleClass.methods.firstOrNull { method ->
        method.name == copyDefaultRef.name &&
            method.parameterTypes.size == copyDefaultRef.parameterTypes.size &&
            method.returnType == copyDefaultRef.returnType
    } ?: throw PatchException("Failed to locate $copyDefaultRef in $textStyleType")

    val copyInstructions = copyDefaultMethod.implementation!!.instructions.toList()
    fun findTextUnitFieldPair(maskBit: Int, label: String): Pair<FieldReference, FieldReference> {
        val bitIndex = copyInstructions.indexOfFirst {
            it is NarrowLiteralInstruction && it.narrowLiteral == maskBit
        }
        if (bitIndex < 0) {
            throw PatchException("Failed to locate $label mask bit ($maskBit) in $copyDefaultRef")
        }
        val window = copyInstructions.subList(bitIndex + 1, minOf(copyInstructions.size, bitIndex + 10))
        val containerField = window.firstOrNull {
            it.opcode == Opcode.IGET_OBJECT &&
                it.getReference<FieldReference>()?.definingClass == textStyleType
        }?.getReference<FieldReference>()
            ?: throw PatchException("Failed to locate $label container field in $copyDefaultRef")
        val valueField = window.firstOrNull {
            it.opcode == Opcode.IGET_WIDE &&
                it.getReference<FieldReference>()?.definingClass == containerField.type
        }?.getReference<FieldReference>()
            ?: throw PatchException("Failed to locate $label value field in ${containerField.type}")
        return containerField to valueField
    }

    val (spanStyleField, fontSizeField) = findTextUnitFieldPair(2, "fontSize")
    val (paragraphStyleField, lineHeightField) = findTextUnitFieldPair(0x20000, "lineHeight")

    textStyleClass.apply {
        addPatchInterface(
            TEXT_STYLE_ACCESS_INTERFACE,
            "patch_getFontSize",
            """
                iget-object v0, p0, $spanStyleField
                iget-wide v0, v0, $fontSizeField
                return-wide v0
            """
        )
        addPatchInterface(
            TEXT_STYLE_ACCESS_INTERFACE,
            "patch_getLineHeight",
            """
                iget-object v0, p0, $paragraphStyleField
                iget-wide v0, v0, $lineHeightField
                return-wide v0
            """
        )
        addPatchInterface(
            TEXT_STYLE_ACCESS_INTERFACE,
            "patch_withTextSize",
            """
                move-object/from16 v0, p0
                const-wide/16 v1, 0x0
                move-wide/from16 v3, p1
                const/4 v5, 0x0
                const/4 v6, 0x0
                const-wide/16 v7, 0x0
                const/4 v9, 0x0
                const/4 v10, 0x0
                const/4 v11, 0x0
                const/4 v12, 0x0
                move-wide/from16 v13, p3
                const/4 v15, 0x0
                const/16 v16, 0x0
                const/16 v17, 0x0
                move/from16 v18, p5
                invoke-static/range { v0 .. v18 }, $copyDefaultRef
                move-result-object v0
                return-object v0
            """
        )
    }

    return textStyleType
}

private fun hookTextLineCaps() {
    val textStyleType = addTextStyleAccess()

    fun MutableMethod.hookTextSection(
        field: FieldReference,
        capMethodName: String,
        scaleMethodName: String,
    ) {
        val instructions = implementation!!.instructions.toList()
        val readIndex = indexOfFirstInstructionOrThrow {
            opcode == Opcode.IGET && getReference<FieldReference>() == field
        }
        val linesRegister = getInstruction<TwoRegisterInstruction>(readIndex).registerA

        // Locate the resolved TextStyle immediately preceding the maxLines read so scaling runs
        // on the final themed/scaled TextStyle without adding extra local registers.
        val styleMoveIndex = (readIndex - 1 downTo 1).firstOrNull { index ->
            val move = instructions[index]
            val invoke = instructions[index - 1]
            move.opcode == Opcode.MOVE_RESULT_OBJECT &&
                (invoke.opcode == Opcode.INVOKE_STATIC || invoke.opcode == Opcode.INVOKE_STATIC_RANGE) &&
                invoke.getReference<MethodReference>()?.returnType == textStyleType
        } ?: throw PatchException("Failed to locate resolved $textStyleType in $this")
        val styleRegister = getInstruction<OneRegisterInstruction>(styleMoveIndex).registerA

        // Insert the later hook first so styleMoveIndex does not shift.
        addInstructions(
            readIndex + 1,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->selectTextSection(Ljava/lang/Object;Ljava/lang/Object;)V
                invoke-static/range { v$linesRegister .. v$linesRegister }, $EXTENSION_CLASS->$capMethodName(I)I
                move-result v$linesRegister
            """
        )
        addInstructions(
            styleMoveIndex + 1,
            """
                invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->selectTextSection(Ljava/lang/Object;Ljava/lang/Object;)V
                invoke-static/range { v$styleRegister .. v$styleRegister }, $EXTENSION_CLASS->$scaleMethodName(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$styleRegister
                check-cast v$styleRegister, $textStyleType
            """
        )
    }

    FeedPostTitleSectionContentFingerprint.method.hookTextSection(
        PostTitleElementToStringFingerprint.instructionMatches[2].fieldReference,
        "capSelectedTitleMaxLines",
        "scaleSelectedTitleStyle"
    )
    PreviewTextSectionMaxLinesFingerprint.method.hookTextSection(
        PreviewTextElementToStringFingerprint.instructionMatches[2].fieldReference,
        "capSelectedPreviewMaxLines",
        "scaleSelectedPreviewStyle"
    )
}

private fun hookVideoResizeMode() {
    GetFitVideoResizeModeFingerprint.method.addInstructions(
        0,
        """
            sget-object t0, $VIDEO_RESIZE_MODE_CLASS->FIT:$VIDEO_RESIZE_MODE_CLASS
            return-object t0
        """
    )

    // Keep zero extra local registers in this 22-register constructor.
    VideoSectionConstructorFingerprint.let {
        val putIndex = it.instructionMatches[0].index
        val modeRegister = it.method.getInstruction<TwoRegisterInstruction>(putIndex).registerA
        it.method.addInstructions(
            putIndex,
            """
                invoke-static/range { v$modeRegister .. v$modeRegister }, $EXTENSION_CLASS->getVideoResizeMode(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$modeRegister
                check-cast v$modeRegister, $VIDEO_RESIZE_MODE_CLASS
            """
        )
    }
}

/**
 * Keeps Reddit's native multi-photo gallery indicators visible inside One Card's framed media Box:
 * clamps the pagination-dot vertical offset so dots are never pushed below the clipped bottom edge,
 * and skips the 3-second auto-hide timer on the native 1/N counter badge for 2+ photo galleries.
 */
private fun hookGalleryIndicators() {
    FeedGalleryCarouselFingerprint.let {
        val offsetIndex = it.instructionMatches[FeedGalleryCarouselFingerprint.INDICATOR_OFFSET_MATCH].index
        val offsetRegister = it.method.getInstruction<TwoRegisterInstruction>(offsetIndex).registerA
        it.method.addInstructions(
            offsetIndex + 1,
            """
                invoke-static/range { v$offsetRegister .. v$offsetRegister }, $EXTENSION_CLASS->clampGalleryIndicatorOffsetDp(F)F
                move-result v$offsetRegister
            """
        )
    }

    CarouselCounterAutoHideFingerprint.let {
        val delayIndex = it.instructionMatches[CarouselCounterAutoHideFingerprint.SET_VISIBLE_MATCH].index + 1
        val returnUnitIndex = it.instructionMatches[CarouselCounterAutoHideFingerprint.RETURN_UNIT_MATCH].index
        it.method.addInstructions(
            delayIndex,
            """
                invoke-static { }, $EXTENSION_CLASS->shouldKeepGalleryCounterVisible()Z
                move-result t0
                if-nez t0, :return_unit
            """,
            ExternalLabel("return_unit", it.method.getInstruction(returnUnitIndex))
        )
    }
}

private fun hookActionBar() {
    GetPlainActionButtonAppearanceFingerprint.method.addInstructions(
        0,
        """
            sget-object t0, $ACTION_BUTTON_APPEARANCE_CLASS->Plain:$ACTION_BUTTON_APPEARANCE_CLASS
            return-object t0
        """
    )
    GetPlainVoteButtonAppearanceFingerprint.method.addInstructions(
        0,
        """
            sget-object t0, $VOTE_BUTTON_APPEARANCE_CLASS->Plain:$VOTE_BUTTON_APPEARANCE_CLASS
            return-object t0
        """
    )

    // Bare (no-pill) action buttons and vote buttons in One Card mode.
    ActionBarButtonFingerprint.method.addInstructions(
        0,
        """
            invoke-static/range { p2 .. p2 }, $EXTENSION_CLASS->getActionButtonAppearance(Ljava/lang/Object;)Ljava/lang/Object;
            move-result-object p2
            check-cast p2, $ACTION_BUTTON_APPEARANCE_CLASS
        """
    )
    ActionBarVoteButtonsFingerprint.method.addInstructions(
        0,
        """
            invoke-static/range { p1 .. p1 }, $EXTENSION_CLASS->getVoteButtonAppearance(Ljava/lang/Object;)Ljava/lang/Object;
            move-result-object p1
            check-cast p1, $VOTE_BUTTON_APPEARANCE_CLASS
        """
    )

    // Left-align repost/share next to comment by clearing `fill` on the comment row's weight element.
    // Scan the live method because CustomizePostLayoutPatch runs before this patch.
    val weightInit = WeightElementFingerprint.matchAll().first().instructionMatches[1].methodReference
    PostActionBarRowFingerprint.method.apply {
        val weightIndex = indexOfFirstInstructionOrThrow {
            opcode == Opcode.INVOKE_DIRECT && getReference<MethodReference>() == weightInit
        }
        val fillRegister = getInstruction(weightIndex).registersUsed[2]
        addInstructions(
            weightIndex,
            """
                invoke-static/range { v$fillRegister .. v$fillRegister }, $EXTENSION_CLASS->shouldFillCommentRow(Z)Z
                move-result v$fillRegister
            """
        )
    }

    hookMinimalFeedActionBar()
}

/**
 * Limits the action bar of One Card feed posts (and only those — never post detail, comments,
 * search, or the media viewer) to upvote, score, and Save.
 */
private fun hookMinimalFeedActionBar() {
    ActionBarVoteStateToStringFingerprint.classDef.addPatchInterface(
        VOTE_STATE_ACCESS_INTERFACE,
        "patch_getOnVoteClick",
        ActionBarVoteStateOnClickFingerprint.instructionMatches[2].fieldReference
    )

    // Wrap the feed post footer's action bar call (after HidePostButtonsPatch ran on it).
    // p1 is FeedContext on Lr6e.b in Reddit 2026.40.0.
    val actionBarMethod = PostFooterFingerprint.instructionMatches.last().methodReference
    PostFooterFingerprint.method.apply {
        val setVoteIndex = indexOfFirstInstructionOrThrow {
            val ref = getReference<MethodReference>()
            ref?.definingClass == HIDE_POST_BUTTONS_EXTENSION_CLASS && ref.name == "setVoteButtonsHidden"
        }
        val voteRegister = getInstruction(setVoteIndex).registersUsed[0]
        val actionBarIndex = indexOfFirstInstructionOrThrow(setVoteIndex) {
            getReference<MethodReference>() == actionBarMethod
        }

        // Insert after the call first (at its control-flow label so HidePostButtonsPatch's skip
        // branch also exits the scope cleanly), then before setVoteButtonsHidden.
        addInstructionsAtControlFlowLabel(
            actionBarIndex + 1,
            "invoke-static { }, $EXTENSION_CLASS->onEndFeedActionBar()V"
        )
        addInstructionsAtControlFlowLabel(
            setVoteIndex,
            """
                invoke-static/range { p1 .. p1 }, $EXTENSION_CLASS->onBeginFeedActionBar(Ljava/lang/Object;)V
                invoke-static/range { v$voteRegister .. v$voteRegister }, $EXTENSION_CLASS->registerFeedVoteState(Ljava/lang/Object;)V
            """
        )
    }

    // Hide the vertical divider (p13) and the downvote button for One Card feed vote groups (p1 = onVoteClick).
    VoteButtonGroupFingerprint.let {
        val downvoteTagIndex = it.instructionMatches[1].index
        it.method.apply {
            val downvoteCallIndex = indexOfFirstInstructionOrThrow(downvoteTagIndex) {
                val ref = getReference<MethodReference>()
                opcode == Opcode.INVOKE_STATIC_RANGE &&
                    ref != null &&
                    ref.returnType == "V" &&
                    ref.parameterTypes.firstOrNull()?.toString() == "Lcom/reddit/ui/compose/ds/VoteButtonDirection;"
            }

            addInstructionsAtControlFlowLabel(
                downvoteCallIndex,
                """
                    invoke-static/range { p1 .. p1 }, $EXTENSION_CLASS->shouldHideDownvote(Ljava/lang/Object;)Z
                    move-result t0
                    if-nez t0, :skip_downvote
                """,
                ExternalLabel("skip_downvote", getInstruction(downvoteCallIndex + 1))
            )

            // p13 is in a high register (v46), so const/16 is required instead of const/4.
            addInstructions(
                0,
                """
                    invoke-static/range { p1 .. p1 }, $EXTENSION_CLASS->shouldHideDownvote(Ljava/lang/Object;)Z
                    move-result t0
                    if-eqz t0, :keep_divider
                    const/16 p13, 0x0
                    :keep_divider
                    nop
                """
            )
        }
    }
}

/**
 * Observes Reddit's active Session inside its own Bearer auth interceptors so OneCardTopComment
 * can query Reddit's own API for the top comment of focused text-only and web-link posts.
 */
private fun hookSessionAuth() {
    val matches = SessionAuthInterceptorFingerprint.matchAll()
    if (matches.isEmpty()) {
        throw PatchException("No Session Bearer auth interceptor matched")
    }
    matches.forEach { match ->
        val getTokenIndex = match.instructionMatches[0].index
        val sessionRegister = match.method.getInstruction(getTokenIndex).registersUsed[0]
        match.method.addInstructionsAtControlFlowLabel(
            getTokenIndex,
            "invoke-static/range { v$sessionRegister .. v$sessionRegister }, " +
                "$TOP_COMMENT_EXTENSION_CLASS->onSessionObserved(Ljava/lang/Object;)V"
        )
    }
}

private fun hookDockLifecycle() {
    MainActivityOnResumeFingerprint.method.addInstruction(
        0,
        "invoke-static { p0 }, $EXTENSION_CLASS->onMainActivityResumed(Landroid/app/Activity;)V"
    )
    MainActivityOnPauseFingerprint.method.addInstruction(
        0,
        "invoke-static { }, $EXTENSION_CLASS->onMainActivityPaused()V"
    )

    PostDetailPagerInflateFingerprint.let {
        it.method.apply {
            val index = it.instructionMatches[2].index
            val register = getInstruction<OneRegisterInstruction>(index).registerA
            addInstruction(
                index + 1,
                "invoke-static { v$register }, $EXTENSION_CLASS->onPostDetailPagerViewCreated(Landroid/view/View;)V"
            )
        }
    }

    ScreenAttachFingerprint.method.addInstruction(
        0,
        "invoke-static { p0 }, $EXTENSION_CLASS->onScreenAttached(Ljava/lang/Object;)V"
    )
    ScreenDetachFingerprint.method.addInstruction(
        0,
        "invoke-static { p0 }, $EXTENSION_CLASS->onScreenDetached(Ljava/lang/Object;)V"
    )
}
