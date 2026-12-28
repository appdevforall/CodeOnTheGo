-ignorewarnings

-dontwarn **
-dontnote **
-dontobfuscate

# ADFA-3604: R8's optimize pass (inlining/method merging) can silently
# retarget a call to the wrong method when it fails to parse Kotlin 2.3.0
# metadata (see "R8: An error occurred when parsing kotlin metadata" in the
# build log) -- observed corrupting calls to utils.TestModeUtilsKt.isTestMode
# into calls to the unrelated, device-missing dalvik.system.VMRuntime.isTestMode,
# crashing every release build on launch. Shrinking (dead-code removal) is
# what actually cuts dex size; the optimize passes are the risky part given
# this R8/Kotlin version mismatch, so disable only optimization.
-dontoptimize

-keep class javax.** { *; }
-keep class jdkx.** { *; }

# keep javac classes
-keep class openjdk.** { *; }

# Android builder model interfaces
-keep class com.android.** { *; }

# Tooling API classes
-keep class org.appdevforall.codeonthego.tooling.** { *; }

# Builder model implementations
-keep class org.appdevforall.codeonthego.builder.model.** { *; }

# lsp/kotlin registers its own IntelliJ project/application services -- some
# by class name in lsp/kotlin/src/main/resources/META-INF/kt-lsp/kt-lsp.xml,
# the rest via ::class literals in
# lsp/kotlin/.../registrar/AnalysisApiServiceProviders.kt, which PicoContainer
# then instantiates reflectively via each class's no-arg constructor. A
# ::class literal doesn't count as an actual `new` call to R8, so it kept
# stripping "unused" no-arg constructors one class at a time as each was
# discovered on-device (ClassNotFoundException on DirectInheritorsProvider,
# then a PicoInitializationException on ModuleDependentsProvider's missing
# constructor). Keep the whole package rather than list every implementation
# class in AnalysisApiServiceProviders.kt individually.
-keep class org.appdevforall.codeonthego.lsp.kotlin.compiler.services.** { *; }

# Kotlin Analysis API (bundled in subprojects/kotlin-analysis-api, used by the
# Kotlin LSP). subprojects/kotlin-analysis-api/consumer-rules.pro keeps every
# class this jar's own IntelliJ plugin XML descriptors and ServiceLoader
# entries reference by name, but on-device testing kept surfacing distinct
# reflection paths that narrow list didn't cover -- not just inside this jar,
# but in other lsp/kotlin runtime dependencies too (Caffeine picks a cache
# implementation from dozens of codegenned variant classes at runtime; a
# protobuf-lite message field is resolved by name string; lsp/kotlin's own
# kt-lsp.xml above; and a NullPointerException deep in IntelliJ's own
# JavaCoreApplicationEnvironment bootstrap, verified absent on an unshrunk
# debug build). Each fix was quick but the next gap kept appearing elsewhere
# in the same dependency graph, so rather than keep discovering them one
# on-device crash at a time, keep every runtime dependency lsp/kotlin pulls in
# whole, except StreamEx (below). This gives up the dex-size reduction for the
# rest of this dependency graph; see ADFA-3604 for the size trade-off.
-keep class org.jetbrains.kotlin.** { *; }
-keep class com.github.benmanes.caffeine.** { *; }
# The broader kotlin.** and kotlinx.coroutines.** keeps further down (added for
# plugins, ADFA-5156) also cover the next three. Keep them anyway: they are the
# Kotlin LSP's own requirement, and ADFA-5164 plans to narrow those rules.
-keep class kotlin.reflect.** { *; }
-keep class kotlin.script.** { *; }
-keep class kotlinx.coroutines.internal.** { *; }
-keep class gnu.trove.** { *; }
# StreamEx, shaded into the same jar, is deliberately not kept whole: R8 traces
# what its callers use. Its only callers are 10 IntelliJ classes the jar
# relocates under org.jetbrains.kotlin.com.intellij (Java PSI plus
# codeInsight.BaseExternalAnnotationsManager), which the org.jetbrains.kotlin.**
# rule above keeps whole, and it does no name-based reflection. Keeping it
# whole cost ~380 KB of dex (ADFA-4647). Re-check both facts when bumping the
# jar (see subprojects/kotlin-analysis-api/consumer-rules.pro).

# Eclipse
-keep class org.eclipse.** { *; }

# JAXP
-keep class jaxp.** { *; }
-keep class org.w3c.** { *; }
-keep class org.xml.** { *; }

# Services
# ServiceLoader instantiates providers reflectively. AGP 9's strict full mode no longer keeps the
# default constructor of a class kept without member rules, so name it explicitly.
-keep @com.google.auto.service.AutoService class ** {
    <init>();
}
-keepclassmembers class ** {
    @com.google.auto.service.AutoService <methods>;
}

# EventBus
-keepclassmembers class ** {
    @org.greenrobot.eventbus.Subscribe <methods>;
}
-keep enum org.greenrobot.eventbus.ThreadMode { *; }
-keepclassmembers class * extends org.greenrobot.eventbus.util.ThrowableFailureEvent {
    <init>(java.lang.Throwable);
}

# Accessed reflectively
-keep class io.github.rosemoe.sora.widget.component.EditorAutoCompletion {
    io.github.rosemoe.sora.widget.component.EditorCompletionAdapter adapter;
    int currentSelection;
}
-keep class org.appdevforall.codeonthego.projects.util.StringSearch {
    packageName(java.nio.file.Path);
}
-keep class * implements org.antlr.v4.runtime.Lexer {
    <init>(...);
}
-keep class * extends org.appdevforall.codeonthego.lsp.java.providers.completion.IJavaCompletionProvider {
    <init>(...);
}
-keep class org.appdevforall.codeonthego.editor.api.IEditor { *; }
-keep class * extends org.appdevforall.codeonthego.inflater.IViewAdapter { *; }
-keep class * extends org.appdevforall.codeonthego.inflater.drawable.IDrawableParser {
    <init>(...);
    android.graphics.drawable.Drawable parse();
    android.graphics.drawable.Drawable parseDrawable();
}
-keep class org.appdevforall.codeonthego.utils.DialogUtils {  public <methods>; }

# Gson model classes deserialized only via reflection (gson.fromJson(...,
# X::class.java)), same "R8 strips the unreachable constructor" issue as
# templates.impl.zip below. Covers OpenedFilesCache/OpenedFile (no prior
# rule) as well as the APK metadata classes already listed individually.
-keep class org.appdevforall.codeonthego.models.** { *; }
-keep class org.appdevforall.codeonthego.lsp.debug.model.** { *; }

# Parcelable
-keepclassmembers class * implements android.os.Parcelable {
  public static final android.os.Parcelable$Creator CREATOR;
}

# Used in preferences
-keep enum org.eclipse.lemminx.dom.builder.EmptyElements { *; }
-keep enum org.appdevforall.codeonthego.xml.permissions.Permission { *; }

# Lots of native methods in tree-sitter
# There are some fields as well that are accessed from native field
-keepclasseswithmembers class ** {
    native <methods>;
}

-keep class com.itsaky.androidide.treesitter.** { *; }

# Protobuf lite: the generated runtime resolves message fields by name via
# reflection (the info string baked into newMessageInfo()), so shrinking a
# "field with no direct bytecode reference" breaks it at runtime with a
# NoSuchFieldException (observed on SyncMetaModels$SyncMeta.projectModelInfo_).
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}

# Retrofit 2
-dontwarn retrofit2.**
-keep class retrofit2.** { *; }

-keepclasseswithmembers class * {
    @retrofit2.http.* <methods>;
}

# OkHttp3
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**

# Gson
-keep class * extends com.google.gson.TypeAdapter
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer

# Gson model classes: nothing calls `new TemplatesIndex(...)` directly --
# only gson.fromJson(..., TemplatesIndex::class.java) does, via reflection.
# With no traceable constructor call, R8 strips the constructor and Gson's
# runtime then reports the class as abstract ("Failed to load template
# archive ... Abstract classes can't be instantiated!").
-keep class org.appdevforall.codeonthego.templates.impl.zip.** { *; }

-keepclassmembers,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}

## Retain generic signatures of TypeToken and its subclasses with R8 version 3.0 and higher.
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

## Themes
-keep enum org.appdevforall.codeonthego.ui.themes.IDETheme {
  *;
}

## Contributor models - deserialized with GSON
-keep class * implements org.appdevforall.codeonthego.contributors.Contributor {
  *;
}

## Pebble templates (documentation pages, and project templates via ZipRecipeExecutor)
# Pebble reaches a lot of itself reflectively, so R8's shrinker can gut classes a template
# depends on. There are three mechanisms, and two of them bit us:
#
#  1. ExpressionParser instantiates unary operator nodes from a class literal:
#     CoreExtension registers `new UnaryOperatorImpl("not", 500, UnaryNotExpression.class)`
#     and the parser later calls Class.newInstance(). With no traceable `new`, R8 strips the
#     constructor and both evaluate() overrides and marks the class abstract, so a template
#     containing `{% if not x %}` fails to parse with "java.lang.Class<...UnaryNotExpression>
#     cannot be instantiated" -- observed serving k/kotlin-stdlib/kotlin/apply.html.
#  2. MemberCacheUtils resolves every template attribute by getField()/getMethods(). That is
#     how `loop.last` reaches ForNode$LoopVariables, whose five getters nothing calls from
#     bytecode. R8 removes them and `loop.last` evaluates to null with no error at all --
#     wrong output rather than a crash, which is harder to notice. layout.pebble renders 3,241
#     of the templated pages in documentation.db and uses `{%- if not loop.last %}`.
#  3. BinaryOperatorImpl has the same Class-based constructor as (1). CoreExtension happens to
#     register binary operators as `OrExpression::new` suppliers, which R8 traces, so nothing
#     is broken today -- but it is public API a custom Extension can reach, and
#     ZipRecipeExecutor loads template-supplied Extensions through ServiceLoader.
#
# Attribute resolution means anything a layout can name is reachable invisibly: both expression
# hierarchies, LoopVariables and its LazyLength/LazyRevIndex values, the `template` and
# `_context` globals (PebbleTemplateImpl and GlobalContext), and every filter, test, function
# and node type a future template might use. Enumerating that list is how you get a fourth
# instance of this bug, so keep the library whole instead. Measured cost against R8 8.8.34:
# ~31 KB over keeping only the two classes we caught, ~39 KB over keeping nothing.
-keep class io.pebbletemplates.pebble.** { *; }

# The one thing the rule above cannot cover: objects *we* hand to PebbleEngine.evaluate() are
# read by the same reflection, so a POJO or Kotlin data class in a template context needs its
# own keep or its properties render empty. Both call sites today
# (DocumentationContentSource.renderNamed and ZipRecipeExecutor.renderTemplateEntry) pass
# Map<String, ...> of JDK types, which Pebble's MapResolver reads without reflection, so no
# app class needs a rule yet. Add one here alongside any new context type.

## GlitchTip crash reporting (via the Sentry SDK; GlitchTip speaks the Sentry protocol)
-keepattributes SourceFile,LineNumberTable
-keep class io.sentry.** { *; }
-dontwarn io.sentry.**

# ADFA-5156: plugins load parent-first through a stock DexClassLoader, so they
# resolve kotlin.** from the app's dex rather than their own bundled stdlib. R8
# cannot see plugin call sites, so it strips every stdlib member the IDE itself
# does not call and plugins die with NoSuchMethodError at runtime (Sketch to UI:
# ArraysKt.maxOrNull([F)). ADFA-5156 first fixed this with -dontshrink, which
# made R8 a pass-through over the whole app to protect one library; ADFA-5195
# replaced it with the targeted keeps below, restoring dead-code removal
# everywhere else.
#
# ADFA-5164 narrows this: freeze the stdlib subset plugins may rely on and have
# plugins bundle the rest. Until then the whole stdlib is the contract, so these
# stay broad -- and note the keeps further up cover only kotlin.reflect,
# kotlin.script and kotlinx.coroutines.internal, not kotlin.collections/text/io/
# sequences, which is the hole maxOrNull([F) fell through.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }

# Same hazard, libraries the app and plugins both ship: the app's shrunk copy
# shadows the plugin's complete one. Union of plugin deps that overlap the app;
# re-audit when a plugin adds one. See docs/research in plugin-examples.
-keep class androidx.fragment.app.** { *; }
-keep class androidx.appcompat.** { *; }
-keep class androidx.core.** { *; }
-keep class androidx.recyclerview.widget.** { *; }
-keep class androidx.constraintlayout.** { *; }
-keep class com.google.android.material.** { *; }
-keep class io.noties.markwon.** { *; }
-keep class com.google.gson.** { *; }
-keep class org.snakeyaml.engine.** { *; }
-keep class io.github.rosemoe.sora.** { *; }
-keep class androidx.cardview.** { *; }
-keep class androidx.viewpager.widget.** { *; }
-keep class androidx.compose.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.savedstate.** { *; }

-keep class com.google.firebase.** { *; }
-keep class com.google.android.gms.** { *; }

## Plugin SPI
## Plugins are loaded dynamically via DexClassLoader, so R8 cannot see their
## implementations of these interfaces. Without these rules, R8 narrows the
## return types of default interface methods (e.g. UIExtension.getEditorTabs
## returning emptyList()) to EmptyList, then inserts CHECKCAST at call sites.
## When a plugin returns a non-EmptyList (listOf(x), mutableListOf(), etc),
## the cast fails at runtime.
-keep class org.appdevforall.codeonthego.plugins.** { *; }
-keep interface org.appdevforall.codeonthego.plugins.** { *; }

## ADFA-3604: JDI's SocketAttachingConnector/SocketListeningConnector are
## loaded via ServiceLoader (META-INF/services), which R8 can't trace, so it
## stripped their no-arg constructors. This surfaced as
## "ServiceConfigurationError: Provider ... could not be instantiated" ->
## "java.lang.Error: no Connectors loaded" from VirtualMachineManagerImpl,
## which the app then reports to the user as a generic "Network access
## error" (the debug-connect failure handler always appends a network
## suggestion regardless of cause) even though this has nothing to do with
## network permissions. This is exactly the exceptions these rules were
## anticipating -- enabling them now that shrinking is genuinely on.
-keep class com.sun.tools.jdi.** { *; }
-keep class com.sun.jdi.** { *; }

## R8 Kotlin metadata workaround for Kotlin 2.3.0 compatibility
## Suppresses D8 errors when parsing kotlin metadata for StopWatch inline functions
-keep class org.appdevforall.codeonthego.utils.StopWatch { *; }
-keepclassmembers class org.appdevforall.codeonthego.utils.StopWatch** { *; }

