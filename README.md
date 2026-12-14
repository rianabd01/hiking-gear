# Hiking Gear

Hiking navigation app for iOS and Android

![Hiking Gear Preview](docs/preview.png)

## Features

- **GPX**: open `.gpx` files, switch map styles and download gpx covered area for offline access.
- **Geospatial PDF**: open georeferenced PDFs (ISO 32000-1 & TerraGo) with live GPS position and GPX route overlays.
- **Hike Record**: record live tracks (duration, distance, elevation), inspect stats, and share routes.
- **Compass**: live device heading with GPS coordinates and elevation.

## Running the App

### Prerequisites

- **JDK 21**
- **Android**: Android Studio or Android SDK (API 24+)
- **iOS**: macOS + Xcode

### Run Tests

```bash
# macOS / Linux
./gradlew :composeApp:jvmTest

# Windows
.\gradlew.bat :composeApp:jvmTest
```

### Android

Open the project in Android Studio and run `:androidApp`, or build and install from the terminal:

```bash
# Build debug APK
./gradlew :androidApp:assembleDebug

# Install on a connected device or running emulator
./gradlew :androidApp:installDebug
```

> On Windows, replace `./gradlew` with `.\gradlew.bat`.

### iOS

Open `iosApp/iosApp.xcodeproj` in Xcode and press Run (`Cmd+R`), or build for the simulator from the terminal:

```bash
xcodebuild -project iosApp/iosApp.xcodeproj -scheme iosApp -configuration Debug \
  -destination 'platform=iOS Simulator,name=iPhone 17' build
```
