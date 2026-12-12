These fixtures contain only generated FFmpeg testsrc2 images and a 440 Hz sine.
They contain no camera footage, credentials or third-party media. Each is 18 s,
128×72, 5 fps, without B pictures, with a keyframe every second and 8 kHz mono
G.711 A-law in 320-byte XM audio units. XM FC/FD/FA wrappers were generated from
the documented frame layout. They are synthetic protocol scenarios, not captures.

Generation: FFmpeg testsrc2 at 128x72:rate=5, -t 18, libx264 ultrafast zerolatency
-g 5 -bf 0; libx265 ultrafast keyint=5:bframes=0:repeat-headers=1; sine at 8000 Hz,
-t 18, -ac 1, pcm_alaw. ffprobe packet pos/size/flags determine complete picture
boundaries. FC headers precede key pictures, FD other pictures; five 320-byte FA
units follow each video picture. Camera-local synthetic start is 2026-12-01
12:30:00. No runtime FFmpeg dependency was added.

AndroidX Test runner and JUnit extension use Apache-2.0 licensing and run only
in the instrumentation APK, not the installed production application.
