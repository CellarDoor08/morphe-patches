/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.reddit.layout.onecard

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.InstructionLocation.MatchAfterImmediately
import app.morphe.patcher.InstructionLocation.MatchAfterWithin
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.newInstance
import app.morphe.patcher.opcode
import app.morphe.patcher.string
import app.morphe.patches.reddit.layout.feedcards.WrapContentHeightFingerprint
import app.morphe.patches.reddit.layout.flair.FeedPostSectionToStringFingerprint
import app.morphe.patches.reddit.layout.flair.FeedPostTitleSectionToStringFingerprint
import app.morphe.patches.reddit.layout.glassnav.ColumnMeasurePolicyToStringFingerprint
import app.morphe.patches.reddit.layout.postbuttons.ActionBarVoteStateToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.GallerySectionToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.ImageSectionToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.PreviewTextSectionToStringFingerprint
import app.morphe.patches.reddit.layout.posttext.VideoSectionToStringFingerprint
import app.morphe.patches.reddit.layout.volumekeys.FeedVisibleItemsFingerprint
import app.morphe.patches.reddit.misc.compose.modifierType
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode

internal const val EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/OneCardFeedPatch;"
internal const val TOP_COMMENT_EXTENSION_CLASS =
    "Lapp/morphe/extension/reddit/patches/OneCardTopComment;"

// region Compose layout helpers.

/**
 * Compose Arrangement.Vertical.arrange(density, totalSize, sizes, outPositions).
 */
internal object ArrangementVerticalArrangeFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.ABSTRACT),
    returnType = "V",
    parameters = listOf("L", "I", "[I", "[I")
)

/**
 * Compose ColumnMeasurePolicy.measure(scope, measurables, constraints).
 * The first four static calls unpack Constraints: minHeight, minWidth, maxHeight, maxWidth.
 */
internal object ColumnMeasurePolicyMeasureFingerprint : Fingerprint(
    classFingerprint = ColumnMeasurePolicyToStringFingerprint,
    returnType = "L",
    parameters = listOf("L", "Ljava/util/List;", "J"),
    filters = listOf(
        methodCall(opcode = Opcode.INVOKE_STATIC_RANGE, parameters = listOf("J"), returnType = "I"),
        methodCall(opcode = Opcode.INVOKE_STATIC_RANGE, parameters = listOf("J"), returnType = "I"),
        methodCall(opcode = Opcode.INVOKE_STATIC_RANGE, parameters = listOf("J"), returnType = "I"),
        methodCall(opcode = Opcode.INVOKE_STATIC_RANGE, parameters = listOf("J"), returnType = "I")
    )
)

/**
 * Compose ColumnMeasurePolicy.placeHelper(...), which constructs the placement lambda and calls
 * MeasureScope.layout$default(scope, width, height, placementBlock).
 */
internal object ColumnMeasurePolicyPlaceHelperFingerprint : Fingerprint(
    classFingerprint = ColumnMeasurePolicyToStringFingerprint,
    returnType = "L",
    parameters = listOf("[L", "L", "I", "[I", "I", "I", "[I", "I", "I", "I"),
    filters = listOf(
        opcode(Opcode.NEW_INSTANCE),
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf("L", "I", "I", "Lkotlin/jvm/functions/Function1;"),
            returnType = "L"
        )
    )
)

/**
 * Compose ColumnMeasurePolicy.createConstraints(mainAxisMin, mainAxisMax, crossAxisMax, isWrap).
 * The first static call is Constraints(minWidth, maxWidth, minHeight, maxHeight).
 */
internal object ColumnMeasurePolicyCreateConstraintsFingerprint : Fingerprint(
    classFingerprint = ColumnMeasurePolicyToStringFingerprint,
    returnType = "J",
    parameters = listOf("I", "I", "I", "Z"),
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_STATIC,
            parameters = listOf("I", "I", "I", "I"),
            returnType = "J"
        )
    )
)

/**
 * Compose Measurable.measure(constraints): Placeable.
 */
internal object MeasurableMeasureFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.ABSTRACT),
    returnType = {
        ColumnMeasurePolicyPlaceHelperFingerprint.originalMethod.parameterTypes[0]
            .toString()
            .removePrefix("[")
    },
    parameters = listOf("J")
)

/**
 * Modifier.height(height), which enforces incoming constraints (unlike requiredHeight).
 */
internal object ModifierHeightFingerprint : Fingerprint(
    classFingerprint = WrapContentHeightFingerprint,
    isStatic = true,
    returnType = { modifierType },
    parameters = { listOf(modifierType, "F") },
    filters = listOf(
        literal(5),
        literal(0),
        literal(0),
        literal(1),
        methodCall(
            name = "<init>",
            parameters = listOf("F", "F", "F", "F", "Z", "Lkotlin/jvm/functions/Function1;", "I")
        )
    )
)

/**
 * Modifier.fillMaxWidth(fraction).
 */
internal object ModifierFillMaxWidthFingerprint : Fingerprint(
    classFingerprint = WrapContentHeightFingerprint,
    isStatic = true,
    returnType = { modifierType },
    parameters = { listOf(modifierType, "F") },
    filters = listOf(
        fieldAccess(
            definingClass = "Landroidx/compose/foundation/layout/Direction;",
            name = "Horizontal"
        ),
        methodCall(
            name = "<init>",
            parameters = listOf("Landroidx/compose/foundation/layout/Direction;", "F")
        )
    )
)

/**
 * Modifier.wrapContentSize(align, unbounded).
 * The first static field read is Alignment.Center.
 */
internal object WrapContentSizeFingerprint : Fingerprint(
    classFingerprint = WrapContentHeightFingerprint,
    isStatic = true,
    returnType = { modifierType },
    parameters = { listOf(modifierType, "L", "Z") },
    filters = listOf(
        opcode(Opcode.SGET_OBJECT),
        fieldAccess(
            definingClass = "Landroidx/compose/foundation/layout/Direction;",
            name = "Both"
        ),
        methodCall(
            name = "<init>",
            parameters = listOf(
                "Landroidx/compose/foundation/layout/Direction;",
                "Z",
                "Lkotlin/jvm/functions/Function2;",
                "Ljava/lang/Object;"
            )
        )
    )
)

/**
 * Compose AspectRatioElement constructor.
 */
internal object AspectRatioElementConstructorFingerprint : Fingerprint(
    name = "<init>",
    returnType = "V",
    parameters = listOf("F", "Z", "Lkotlin/jvm/functions/Function1;"),
    filters = listOf(
        string("aspectRatio "),
        string(" must be > 0")
    )
)

/**
 * Modifier.aspectRatio(ratio, matchHeightConstraintsFirst), with parameters (ratio, modifier, matchHeightFirst).
 */
internal object ModifierAspectRatioFingerprint : Fingerprint(
    isStatic = true,
    returnType = { modifierType },
    parameters = { listOf("F", modifierType, "Z") },
    filters = listOf(
        newInstance(type = { AspectRatioElementConstructorFingerprint.originalClassDef.type })
    )
)

/**
 * LazyListMeasureResult constructor. Stores visibleItemsInfo, viewportStartOffset,
 * viewportEndOffset, and totalItemsCount in consecutive fields.
 */
internal object LazyListMeasureResultConstructorFingerprint : Fingerprint(
    definingClass = { FeedVisibleItemsFingerprint.instructionMatches[4].fieldReference.definingClass },
    name = "<init>",
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT,
            reference = { FeedVisibleItemsFingerprint.instructionMatches[4].fieldReference }
        ),
        // viewportEndOffset.
        fieldAccess(
            opcode = Opcode.IPUT,
            definingClass = "this",
            type = "I",
            location = MatchAfterImmediately()
        ),
        // totalItemsCount.
        fieldAccess(
            opcode = Opcode.IPUT,
            definingClass = "this",
            type = "I",
            location = MatchAfterImmediately()
        )
    )
)

// endregion

// region Feed post unit and section composables.

/**
 * Post unit composable of FeedPostSection (not PostPreviewSection).
 */
internal object FeedPostSectionUnitFingerprint : Fingerprint(
    classFingerprint = FeedPostSectionToStringFingerprint,
    returnType = "V",
    filters = listOf(
        string("_unit")
    )
)

/**
 * PostTitleElement.toString, used to locate its maxLines field.
 */
internal object PostTitleElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PostTitleElement(linkId="),
        string(", maxLines="),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "I",
            location = MatchAfterWithin(8)
        )
    )
)

/**
 * FeedPostTitleSection composable that reads PostTitleElement.maxLines.
 */
internal object FeedPostTitleSectionContentFingerprint : Fingerprint(
    classFingerprint = FeedPostTitleSectionToStringFingerprint,
    returnType = "V",
    parameters = listOf("L", "L", "I"),
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET,
            reference = { PostTitleElementToStringFingerprint.instructionMatches[2].fieldReference }
        )
    )
)

/**
 * PreviewTextElement.toString, used to locate its numberOfLines field.
 */
internal object PreviewTextElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PreviewTextElement(linkId="),
        string(", numberOfLines="),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "I",
            location = MatchAfterWithin(5)
        )
    )
)

/**
 * PreviewTextSection composable that reads PreviewTextElement.numberOfLines.
 */
internal object PreviewTextSectionMaxLinesFingerprint : Fingerprint(
    classFingerprint = PreviewTextSectionToStringFingerprint,
    returnType = "V",
    parameters = listOf("L", "L", "I"),
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET,
            reference = { PreviewTextElementToStringFingerprint.instructionMatches[2].fieldReference }
        )
    )
)

/**
 * VideoSection constructor, which stores RedditPlayerResizeMode.
 */
internal object VideoSectionConstructorFingerprint : Fingerprint(
    classFingerprint = VideoSectionToStringFingerprint,
    name = "<init>",
    returnType = "V",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IPUT_OBJECT,
            definingClass = "this",
            type = "Lcom/reddit/videoplayer/player/RedditPlayerResizeMode;"
        )
    )
)

// endregion

// region Media dimension models.

internal object CellMediaSourceElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("CellMediaSourceElement(path="),
        string(", size="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            location = MatchAfterWithin(4)
        )
    )
)

internal object MediaSizeConstructorFingerprint : Fingerprint(
    definingClass = { CellMediaSourceElementToStringFingerprint.instructionMatches[2].fieldReference.type },
    name = "<init>",
    returnType = "V",
    parameters = listOf("I", "I"),
    filters = listOf(
        // width.
        fieldAccess(opcode = Opcode.IPUT, definingClass = "this", type = "I"),
        // height.
        fieldAccess(opcode = Opcode.IPUT, definingClass = "this", type = "I", location = MatchAfterImmediately())
    )
)

internal object PostSelfImageElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PostSelfImageElement(linkId="),
        string(", preview="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { CellMediaSourceElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(6)
        ),
        string(", translatedPreview="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { CellMediaSourceElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(4)
        ),
        string(", showTranslation="),
        fieldAccess(
            opcode = Opcode.IGET_BOOLEAN,
            definingClass = "this",
            location = MatchAfterWithin(4)
        )
    )
)

internal object VideoElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("VideoElement(linkId="),
        string(", preview="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { CellMediaSourceElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(4)
        ),
        string(", width="),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "I",
            location = MatchAfterWithin(4)
        ),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "I",
            location = MatchAfterWithin(8)
        )
    )
)

internal object GalleryElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("GalleryElement(linkId="),
        string(", pages="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = "Ljava/util/List;",
            location = MatchAfterWithin(4)
        ),
        string(", galleryItemPosition="),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "I",
            location = MatchAfterWithin(6)
        )
    )
)

internal object GalleryPageElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("GalleryPageElement(mediaSource="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { CellMediaSourceElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(4)
        )
    )
)

internal object PostMediaWebsiteElementToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("PostMediaWebsiteElement(linkId="),
        string(", preview="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { CellMediaSourceElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(6)
        )
    )
)

internal object ImageSectionDataFieldFingerprint : Fingerprint(
    classFingerprint = ImageSectionToStringFingerprint,
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { PostSelfImageElementToStringFingerprint.originalClassDef.type }
        )
    )
)

internal object GallerySectionDataFieldFingerprint : Fingerprint(
    classFingerprint = GallerySectionToStringFingerprint,
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { GalleryElementToStringFingerprint.originalClassDef.type }
        )
    )
)

internal object VideoSectionDataFieldFingerprint : Fingerprint(
    classFingerprint = VideoSectionToStringFingerprint,
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { VideoElementToStringFingerprint.originalClassDef.type }
        )
    )
)

internal object YouTubeSectionSizeFieldsFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("YoutubeVideoSection(width="),
        fieldAccess(opcode = Opcode.IGET, definingClass = "this", type = "I", location = MatchAfterWithin(3)),
        fieldAccess(opcode = Opcode.IGET, definingClass = "this", type = "I", location = MatchAfterImmediately())
    )
)

internal object FeedMediaContentLinkSectionToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string("FeedMediaContentLinkSection(data="),
        fieldAccess(
            opcode = Opcode.IGET_OBJECT,
            definingClass = "this",
            type = { PostMediaWebsiteElementToStringFingerprint.originalClassDef.type },
            location = MatchAfterWithin(4)
        )
    )
)

// endregion

// region Section role markers.

private fun sectionToStringFingerprint(prefix: String) = Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    filters = listOf(string(prefix))
)

internal val MetadataHeaderSectionToStringFingerprint =
    sectionToStringFingerprint("MetadataHeaderSection(data=")
internal val NewsFeedPostHeaderSectionToStringFingerprint =
    sectionToStringFingerprint("NewsFeedPostHeaderSection(data=")
internal val NewsProfileMetadataSectionToStringFingerprint =
    sectionToStringFingerprint("NewsProfileMetadataSection(data=")
internal val IndicatorsSectionToStringFingerprint =
    sectionToStringFingerprint("IndicatorsSection(data=")
internal val RichTextRecommendationContextSectionToStringFingerprint =
    sectionToStringFingerprint("RichTextRecommendationContextSection(data=")

internal val FeedPostScoreActionBarSectionToStringFingerprint =
    sectionToStringFingerprint("FeedPostScoreActionBarSection(data=")
internal val FeedPostScoreActionBarRedesignSectionToStringFingerprint =
    sectionToStringFingerprint("FeedPostScoreActionBarRedesignSection(data=")
internal val FeedPostAwardsBarSectionToStringFingerprint =
    sectionToStringFingerprint("FeedPostAwardsBarSection(data=")
internal val PostMetricSectionToStringFingerprint =
    sectionToStringFingerprint("PostMetricSection(data=")
internal val ModeratorActionSectionToStringFingerprint =
    sectionToStringFingerprint("ModeratorActionSection(data=")
internal val ReminderStatusBarSectionToStringFingerprint =
    sectionToStringFingerprint("ReminderStatusBarSection(data=")

internal val LinkPreviewCardSectionToStringFingerprint =
    sectionToStringFingerprint("LinkPreviewCardSection(data=")
internal val PostTitleWithThumbnailSectionToStringFingerprint =
    sectionToStringFingerprint("PostTitleWithThumbnailSection(linkId=")
internal val TitleWithLinkedPreviewSectionToStringFingerprint =
    sectionToStringFingerprint("TitleWithLinkedPreviewSection(linkId=")
internal val TitleWithThumbnailCollapsedSectionToStringFingerprint =
    sectionToStringFingerprint("TitleWithThumbnailCollapsedSection(data=")
internal val CrosspostSectionToStringFingerprint =
    sectionToStringFingerprint("CrosspostSection(crosspostElement=")
internal val PollSectionToStringFingerprint =
    sectionToStringFingerprint("PollSection(identifier=")
internal val CustomPostSectionToStringFingerprint =
    sectionToStringFingerprint("CustomPostSection(data=")
internal val ChromelessCustomPostSectionToStringFingerprint =
    sectionToStringFingerprint("ChromelessCustomPostSection(linkId=")

/**
 * QSF-tracked section wrapper (Lmm60 on 2026.40.0) returned by FeedConverter when Reddit's QSF
 * tracking wraps a section; its first field stores the wrapped inner section.
 */
internal object QsfTrackedSectionConstructorFingerprint : Fingerprint(
    name = "<init>",
    returnType = "V",
    parameters = listOf(
        "L",
        "Ljava/lang/String;",
        "Z",
        "Lkotlin/jvm/functions/Function1;",
        "Lcom/reddit/qsf/components/QsfDeliveryContext;",
        "L",
        "Lkotlin/jvm/functions/Function0;",
        "Lkotlin/jvm/functions/Function2;"
    ),
    filters = listOf(
        fieldAccess(opcode = Opcode.IPUT_OBJECT, definingClass = "this")
    )
)

// endregion

// region Minimal action bar and session observation.

internal object ActionBarVoteStateOnClickFingerprint : Fingerprint(
    classFingerprint = ActionBarVoteStateToStringFingerprint,
    name = "toString",
    returnType = "Ljava/lang/String;",
    filters = listOf(
        string(", onVoteClick="),
        methodCall(name = "append", location = MatchAfterImmediately()),
        fieldAccess(opcode = Opcode.IGET_OBJECT, definingClass = "this", location = MatchAfterImmediately())
    )
)

/**
 * VoteButtonGroup composable (Ls1i0.P on 2026.40.0): p1 is onVoteClick, p13 is showDivider.
 */
internal object VoteButtonGroupFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        string("voteButtonGroup_upvote"),
        string("voteButtonGroup_downvote")
    )
)

/**
 * OkHttp interceptors that attach Reddit's active Session Bearer token to outgoing requests.
 */
internal object SessionAuthInterceptorFingerprint : Fingerprint(
    parameters = listOf($$"Lokhttp3/Interceptor$Chain;"),
    returnType = "Lokhttp3/Response;",
    filters = listOf(
        methodCall(
            opcode = Opcode.INVOKE_INTERFACE,
            definingClass = "Lcom/reddit/session/Session;",
            name = "getToken",
            returnType = "Ljava/lang/String;"
        ),
        string("Bearer ")
    )
)

// endregion

// region Gallery pagination counter and dots.

/**
 * Inner lambda of feed ImageGallery (Lb9p.invoke on 2026.40.0) that passes the pagination-dot
 * vertical offset (desiredHeight - measuredHeight) into the indicator lambda.
 */
internal object FeedGalleryCarouselFingerprint : Fingerprint(
    name = "invoke",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;", "Ljava/lang/Object;"),
    filters = listOf(
        string("_image_gallery_carousel"),
        fieldAccess(
            opcode = Opcode.IGET,
            definingClass = "this",
            type = "F",
            location = MatchAfterWithin(6)
        ),
        methodCall(
            opcode = Opcode.INVOKE_DIRECT,
            name = "<init>",
            parameters = listOf("F"),
            returnType = "V",
            location = MatchAfterImmediately()
        )
    )
) {
    const val INDICATOR_OFFSET_MATCH = 1
}

/**
 * CarouselDefaults.paginationCounterVisible coroutine, which shows the native 1/N badge when
 * pageCount >= 2 and hides it again after a 3-second delay. Verified on 2026.40.0.
 */
internal object CarouselCounterAutoHideFingerprint : Fingerprint(
    definingClass = $$"Lcom/reddit/ui/compose/ds/CarouselDefaults$paginationCounterVisible$1$1;",
    name = "invokeSuspend",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/Object;"),
    filters = listOf(
        fieldAccess(
            opcode = Opcode.SGET_OBJECT,
            definingClass = "Ljava/lang/Boolean;",
            name = "TRUE",
            type = "Ljava/lang/Boolean;"
        ),
        methodCall(
            opcode = Opcode.INVOKE_INTERFACE,
            name = "setValue",
            parameters = listOf("Ljava/lang/Object;"),
            returnType = "V",
            location = MatchAfterImmediately()
        ),
        fieldAccess(
            opcode = Opcode.SGET_OBJECT,
            definingClass = "Lkotlin/Unit;",
            type = "Lkotlin/Unit;"
        )
    )
) {
    const val SET_VISIBLE_MATCH = 1
    const val RETURN_UNIT_MATCH = 2
}

// endregion

// region Extension constant getters.

internal object GetPlainActionButtonAppearanceFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "getPlainActionButtonAppearance",
    returnType = "Ljava/lang/Object;"
)

internal object GetPlainVoteButtonAppearanceFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "getPlainVoteButtonAppearance",
    returnType = "Ljava/lang/Object;"
)

internal object GetFitVideoResizeModeFingerprint : Fingerprint(
    definingClass = EXTENSION_CLASS,
    name = "getFitVideoResizeMode",
    returnType = "Ljava/lang/Object;"
)

// endregion
