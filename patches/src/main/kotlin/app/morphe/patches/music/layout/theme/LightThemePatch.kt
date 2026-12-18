/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/6665
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.layout.theme

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.getReference
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.shared.MusicActivityOnCreateFingerprint
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import app.morphe.util.findInstructionIndicesReversed
import app.morphe.util.findMutableMethodOf
import app.morphe.util.indexOfFirstInstruction
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val EXTENSION_CLASS = "Lapp/morphe/extension/music/patches/theme/LightThemePatch;"

private const val DIALOG_CLASS = "Landroid/app/Dialog;"
private const val POPUP_WINDOW_CLASS = "Landroid/widget/PopupWindow;"

/**
 * Dialog classes of the framework, which are not in the app and so cannot be walked up to [DIALOG_CLASS].
 */
private val frameworkDialogClasses = setOf(
    DIALOG_CLASS,
    "Landroid/app/AlertDialog;",
    "Landroid/app/ProgressDialog;",
    "Landroid/app/DatePickerDialog;",
    "Landroid/app/TimePickerDialog;",
)

private val popupWindowClasses = setOf(POPUP_WINDOW_CLASS)

private val popupShowMethods = setOf("showAsDropDown", "showAtLocation")

private enum class WindowCall(val hook: String) {
    DIALOG_SHOW("onDialogShown($DIALOG_CLASS)V"),
    POPUP_SHOW("onPopupShown($POPUP_WINDOW_CLASS)V"),
}

/**
 * Dialogs, sheets and popups are windows of their own, which the inverted layer of the activity
 * does not reach. Every place the app shows one is followed by a call that inverts it as well.
 */
private fun hookWindowCalls() {
    val ancestorsCache = mutableMapOf<String, Set<String>>()

    // The type and its superclasses, as far as they are classes of the app.
    fun ancestors(type: String): Set<String> = ancestorsCache.getOrPut(type) {
        setOf(type) + (classDefByOrNull(type)?.superclass?.let(::ancestors) ?: emptySet())
    }

    fun extends(type: String, roots: Set<String>) = ancestors(type).any { it in roots }

    fun windowCallOf(instruction: Instruction): WindowCall? {
        if (instruction.opcode != Opcode.INVOKE_VIRTUAL && instruction.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
            return null
        }
        val reference = instruction.getReference<MethodReference>() ?: return null
        if (reference.returnType != "V") return null

        return when (reference.name) {
            "show" -> WindowCall.DIALOG_SHOW.takeIf {
                reference.parameterTypes.isEmpty() && extends(reference.definingClass, frameworkDialogClasses)
            }

            in popupShowMethods -> WindowCall.POPUP_SHOW.takeIf {
                extends(reference.definingClass, popupWindowClasses)
            }

            else -> null
        }
    }

    fun Method.hasWindowCall() = implementation?.instructions?.any { windowCallOf(it) != null } == true

    val classesToPatch = mutableListOf<Pair<ClassDef, List<Method>>>()
    classDefForEach { classDef ->
        if (classDef.type == EXTENSION_CLASS) return@classDefForEach

        val methods = classDef.methods.filter { it.hasWindowCall() }
        if (methods.isNotEmpty()) classesToPatch += classDef to methods
    }

    classesToPatch.forEach { (classDef, methods) ->
        val mutableClass = mutableClassDefBy(classDef)

        methods.map(mutableClass::findMutableMethodOf).forEach { method ->
            method.findInstructionIndicesReversed { windowCallOf(this) != null }.forEach { index ->
                val instruction = method.getInstruction(index)
                val call = windowCallOf(instruction)!!
                val receiver = when (instruction) {
                    is FiveRegisterInstruction -> instruction.registerC
                    is RegisterRangeInstruction -> instruction.startRegister
                    else -> return@forEach
                }

                // The range form takes any register, unlike the 4 bit registers of the short form.
                method.addInstruction(
                    index + 1,
                    "invoke-static/range { v$receiver .. v$receiver }, $EXTENSION_CLASS->${call.hook}"
                )
            }
        }
    }
}

/**
 * Photos are the images Glide loads from the network, which are restored to their own colors,
 * while icons stay inverted with the rest of the app. The image is tagged where Glide hands it
 * over with its model, and again where the app wraps the bitmap into its own drawable.
 */
private fun hookImageSources() {
    GlideOnResourceReadyFingerprint.let {
        it.method.apply {
            val resultIndex = it.instructionMatches[3].index
            val resultRegister = getInstruction<OneRegisterInstruction>(resultIndex).registerA
            val modelField = getInstruction(it.instructionMatches[4].index).getReference<FieldReference>()!!

            addInstructions(
                resultIndex + 1,
                """
                    iget-object t0, p0, $modelField
                    invoke-static { t0, v$resultRegister }, $EXTENSION_CLASS->onImageLoaded(Ljava/lang/Object;Ljava/lang/Object;)V
                """
            )
        }
    }

    hookBitmapDrawableConstructors(BitmapImageDrawableConstructorFingerprint.classDef)
    hookBitmapDrawableConstructors(RoundedDrawableConstructorFingerprint.classDef)
}

/**
 * The drawables the app wraps a loaded bitmap into pass the bitmap on, right after the
 * superclass constructor, before the constructor reuses the parameter registers.
 */
private fun hookBitmapDrawableConstructors(classDef: ClassDef) {
    mutableClassDefBy(classDef).methods.filter { method ->
        method.name == "<init>" && method.parameterTypes.firstOrNull() == "Landroid/graphics/Bitmap;"
    }.forEach { method ->
        val superIndex = method.indexOfFirstInstruction(
            methodCall(definingClass = classDef.superclass, name = "<init>", opcode = Opcode.INVOKE_DIRECT)
        )
        // A constructor that delegates to another one.
        if (superIndex < 0) return@forEach

        method.addInstruction(
            superIndex + 1,
            "invoke-static/range { p0 .. p1 }, $EXTENSION_CLASS->onImageDrawable(" +
                    "Landroid/graphics/drawable/Drawable;Landroid/graphics/Bitmap;)V"
        )
    }
}

@Suppress("unused")
val lightThemePatch = patch(
    name = "Light theme",
    description = "Adds an option to show the app in light colors.",
    default = false
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        PreferenceScreen.APPEARANCE.addPreferences(
            SwitchPreference("morphe_music_light_theme", summary = true)
        )

        MusicActivityOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->applyLightTheme(Landroid/app/Activity;)V"
        )

        hookWindowCalls()
        hookImageSources()
    }
}
