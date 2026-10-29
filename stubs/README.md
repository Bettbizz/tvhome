Compile-only stand-ins for two hidden Android classes the AI DJ engine (DjEngine, run as root) subclasses or
receives: android.media.audiopolicy.AudioPolicy.AudioPolicyFocusListener and android.media.AudioFocusInfo. They are
not in the public SDK; the real ones on the TV are used at run time. Rebuild app/libs/hidden-stubs.jar with:
  javac --release 8 -d stubs/out stubs/src/android/media/AudioFocusInfo.java stubs/src/android/media/audiopolicy/AudioPolicy.java
  then zip the classes in stubs/out into app/libs/hidden-stubs.jar (any zip tool; class paths from the jar root)
