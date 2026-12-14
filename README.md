# Hiking Gear

Hiking navigation app for iOS and Android

![Hiking Gear Preview](docs/preview.png)

## Features

- **GPX**: open `.gpx` files, switch map styles and download gpx covered area for offline access.
- **Geospatial PDF**: open georeferenced PDFs (ISO 32000-1 & TerraGo) via PDFKit with live GPS position and GPX route overlays.
- **Hike Record**: record live tracks (duration, distance, elevation), inspect stats, and share routes.
- **Compass**: live device heading with GPS coordinates and elevation.

## Running the App

### Prerequisites

- macOS + Xcode (for iOS) or Android SDK (for Android)
- OpenJDK 21

### Run Tests

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
./gradlew :composeApp:jvmTest :composeApp:iosSimulatorArm64Test --no-daemon
```

### Build & Run on iOS

Open `iosApp/iosApp.xcodeproj` in Xcode and press Run (`Cmd+R`), or build from the terminal for the simulator:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -destination 'platform=iOS Simulator,name=iPhone 17' build
```

### Build on Android

```bash
./gradlew :androidApp:assembleDebug --no-daemon
```

If you use **Zed**, all KMP test, compile, Android, and iOS simulator launch tasks are preconfigured in `.zed/tasks.json`.
