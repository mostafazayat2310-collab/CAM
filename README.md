# LiteCam

Lightweight Android camera app built with Kotlin, Camera2, OpenGL ES 2.0, MediaCodec, and ML Kit.

## Features
- **Continuous Recording Across Camera Flips**: Switch between front and back cameras mid-recording without stopping or splitting the output file via a persistent EGL14/GLES2.0 pipeline.
- **Multiple Formats & Resolutions**: MP4 (H.264 / HEVC), WebM (VP9 / VP8), and 3GP (H.264) with 48 kHz mono audio (AAC / Opus) saved directly to `Movies/LiteCam` via MediaStore. Selectable 720p, 1080p, and 4K.
- **Background Recording**: Foreground service (`camera|microphone`) with a persistent notification and Stop action.
- **Portrait Video Mode**: Real-time background blur on both front and back cameras (preview + recorded video) powered by ML Kit Selfie Segmentation (`STREAM_MODE`), temporal smoothing, and 2-pass separable Gaussian blur in GLSL (capped at 1080p).
- **Cinematic Filter**: Real-time teal/orange grade, contrast boost, vignette, subtle film grain, and optional 2.39:1 letterbox bars.
- **Document Scanner**: ML Kit Document Scanner saving PDFs to `Documents/LiteCam` and JPEGs to `Pictures/LiteCam`.

## Build
Built automatically via GitHub Actions (`.github/workflows/build.yml`) using Gradle 8.7 and JDK 17:
```bash
gradle :app:assembleRelease --no-daemon
```
