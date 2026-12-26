# Shrink only. Without renaming, stack traces stay readable, and the native code of the Proton libraries finds
# its classes by name.
-dontobfuscate

# The SDK's native code holds its Kotlin objects only weakly. What keeps them alive can be a field that nothing
# reads, which R8 removes: the log then fills with "Object was recycled for: onCallback".
-keep class me.proton.drive.sdk.** { *; }
