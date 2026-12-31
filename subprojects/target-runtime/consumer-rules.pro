# CoGo's debugger finds StartGate by name and sets its field over JDI; an app's R8 must not
# rename or strip either (ADFA-7162).
-keep class org.appdevforall.codeonthego.targetruntime.StartGate { *; }
