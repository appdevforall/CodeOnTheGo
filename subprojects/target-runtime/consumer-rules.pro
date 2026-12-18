# The manifest names the provider and service, and CoGo calls the AIDL stubs by transaction code;
# an app's R8 must not rename or strip them (ADFA-7190 D1: the profiler measures a release build).
-keep class org.appdevforall.codeonthego.targetruntime.** { *; }
