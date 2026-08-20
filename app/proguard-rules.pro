# R8: full shrinking + optimization, but keep original names.
# This is a sideloaded dev tool: readable stack traces in logcat are worth a few
# hundred KB of string pool. Renaming does not change execution speed.
-dontobfuscate

# No reflection anywhere in stoa.* — no keep rules needed for our own code.
# AndroidX/Compose/coroutines ship their own consumer rules.
