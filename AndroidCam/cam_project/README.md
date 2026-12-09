# Ghitara Security Camera System

## Structure
- `android_app/`: Complete Kotlin Android Studio project with CameraX, motion detection with red exclusion box, 8 FPS low-res recording, local Ktor web server, and reverse TCP/UDP tunnel client.
- `cpp_server/`: Multi-threaded C++17 relay server (`server.cpp` + `CMakeLists.txt`).

## Quick Start
1. **C++ Server (`ghitara.com`):**
   - Update `SERVER_SECRET_TOKEN` in `cpp_server/server.cpp`.
   - Build: `g++ -std=c++17 -O2 -pthread server.cpp -o ghitara_cam_server`
   - Run: `./ghitara_cam_server` (opens TCP `9000` for cameras, UDP `9001`, and TCP `8080` for browsers).
2. **Android App:**
   - Open `android_app/` in Android Studio and build/install on your phone.
   - Enter your `ghitara.com` settings and token, tap **Test Connection**, then **Save & Connect**.
   - Drag on the top 1/3 camera viewport to exclude motion areas and tap **Start Surveillance**.
