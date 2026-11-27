# AllSet Android

AllSet is a native Android app built with Kotlin and Jetpack Compose, with a Python API backend. This repository contains both parts so they can be opened and run together.

## Run the backend

On macOS, open `allset-backend/start.command` and leave its Terminal window running. The API listens on port `8787` and stores local data in `allset-backend/data/`.

## Run the Android app

Open the `allset-android` folder in Android Studio, wait for Gradle sync, choose an emulator, then press **Run**. The emulator connects to the Mac API at `http://10.0.2.2:8787`. On Android 17, allow the app's **Local network** permission when prompted.

## Repository contents

- `allset-android/` — native Android Studio project.
- `allset-backend/` — Python API and setup instructions.

Local SQLite data, Android build output, and the separate web preview are excluded from Git.

For more setup and API details, see `allset-android/README.md` and `allset-backend/README.md`.
