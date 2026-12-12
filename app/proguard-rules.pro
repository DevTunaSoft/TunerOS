# TunerOS release (R8) keep-rules.
#
# Why this file exists: app/build.gradle.kts enables isMinifyEnabled +
# isShrinkResources for the release buildType. The audit on 2026-12-11 found
# NO reflection, JNI, Class.forName or string-based lookup in production
# sources (:app/:core src/main) - all reflection lives in test sources, which
# R8 never processes. Media3 ships its own consumer keep-rules. These rules
# are a small, explicit safety net for the two production name-lookups that do
# exist, so a future refactor cannot silently break them via obfuscation:
#
#   1. RecordingState is persisted by NAME in the SQLite recordings catalog
#      (RecordingCatalog state TEXT) and read back with valueOf() in
#      RecordingSink.kt. R8 by default renames enum CONSTANT FIELDS
#      (verified in mapping.txt: COMPLETED -> g), which changes Enum.name()
#      and would corrupt the persisted format across builds. values()/valueOf()
#      alone do not protect the constants. Keep the enum type and all members
#      so names stay stable. Replace this with an explicit persisted-string
#      mapping only if the catalog format is migrated deliberately.
#   2. Manifest entry points (.MainActivity, services, receivers) are kept by
#      the default proguard-android-optimize.txt rules; nothing extra needed.
#
# Do NOT add broad -keep rules here to "make minify pass". If a future change
# adds reflection/JNI/serialization, document the specific need, add the
# narrowest rule, and re-verify with :app:assembleRelease plus unit tests.
# No secrets, URLs, keys or provider data belong in this file.

# Persisted recording-state enum: names are stored on disk and read back with
# valueOf(), so the type and its constant fields must never be renamed.
-keep class com.devtunasoft.tuneros.core.RecordingState { *; }
